package dev.agentrr.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import dev.agentrr.core.Event;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Transparent recording proxy. Each request is forwarded upstream and the response is
 * streamed back chunk-by-chunk as it arrives (SSE stays live for the agent) while being
 * teed into the object store along with per-chunk timing.
 */
public class Recorder implements HttpHandler {
    protected final Store store;
    protected final String runId;
    protected final Snapshotter snapshotter;
    protected final Normalizer normalizer;
    protected final Upstreams upstreams;
    protected final long startNanos = System.nanoTime();
    protected final AtomicInteger seq = new AtomicInteger();
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private volatile HttpServer server;

    public Recorder(Store store, String runId, Snapshotter snapshotter, Normalizer normalizer, Upstreams upstreams) {
        this.store = store;
        this.runId = runId;
        this.snapshotter = snapshotter;
        this.normalizer = normalizer;
        this.upstreams = upstreams;
    }

    public int start(int port) {
        server = Http.start(port, this);
        return server.getAddress().getPort();
    }

    /**
     * Waits (up to 15s) for in-flight exchanges to finish persisting, then stops. The agent can
     * finish reading a response, and exit, before the handler has written the event to disk.
     */
    public void stop() {
        long deadline = System.currentTimeMillis() + 15_000;
        synchronized (inflightLock) {
            while (inflight > 0 && System.currentTimeMillis() < deadline) {
                try {
                    inflightLock.wait(Math.max(1, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (server != null) server.stop(0);
    }

    public int eventCount() {
        return seq.get();
    }

    private final Object inflightLock = new Object();
    private int inflight;

    @Override
    public final void handle(HttpExchange ex) throws IOException {
        synchronized (inflightLock) {
            inflight++;
        }
        try {
            exchange(ex);
        } finally {
            synchronized (inflightLock) {
                inflight--;
                inflightLock.notifyAll();
            }
        }
    }

    protected void exchange(HttpExchange ex) throws IOException {
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            Event e = begin(ex, body);
            forward(ex, body, e);
            store.appendEvent(runId, e);
        } catch (RuntimeException err) {
            System.err.println("agentrr: proxy error: " + err);
            throw err;
        }
    }

    /** Builds the request half of an event and snapshots the workspace for model turns. */
    protected Event begin(HttpExchange ex, byte[] body) {
        Event e = new Event();
        e.seq = seq.incrementAndGet();
        e.t = elapsedMs(startNanos);
        String pathAndQuery = ex.getRequestURI().getRawPath()
                + (ex.getRequestURI().getRawQuery() == null ? "" : "?" + ex.getRequestURI().getRawQuery());
        e.method = ex.getRequestMethod();
        e.path = pathAndQuery;
        e.provider = Upstreams.provider(pathAndQuery);
        e.kind = Upstreams.isLlmPath(pathAndQuery) ? "llm" : "aux";
        e.reqHeaders = Http.redact(ex.getRequestHeaders(), Http.SKIP_REQUEST);
        e.reqBody = store.objects.put(body);
        e.matchKey = normalizer.matchKey(e.method, pathAndQuery, body);
        if (e.isLlm() && snapshotter != null) e.snapshot = snapshotter.snapshot();
        return e;
    }

    /** Forwards to the real provider, streaming the response back while recording it into {@code e}. */
    protected void forward(HttpExchange ex, byte[] body, Event e) throws IOException {
        long t0 = System.nanoTime();
        Upstreams.Route route = upstreams.route(e.path);
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(route.url()))
                .timeout(Duration.ofMinutes(30))
                .method(e.method, body.length == 0 && ("GET".equals(e.method) || "HEAD".equals(e.method))
                        ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        ex.getRequestHeaders().forEach((k, vs) -> {
            if (k == null || Http.SKIP_REQUEST.contains(k.toLowerCase(Locale.ROOT))) return;
            for (String v : vs) {
                try {
                    rb.header(k, v);
                } catch (IllegalArgumentException ignored) {
                    // header the JDK client refuses to set; it manages it itself
                }
            }
        });

        HttpResponse<InputStream> resp;
        try {
            resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException err) {
            e.status = 502;
            e.error = "upstream unreachable: " + err.getMessage();
            e.respBody = store.objects.put(new byte[0]);
            e.durationMs = elapsedMs(t0);
            Http.sendJsonError(ex, 502, "api_error", "agentrr: " + e.error);
            return;
        } catch (InterruptedException err) {
            Thread.currentThread().interrupt();
            throw new IOException(err);
        }

        e.status = resp.statusCode();
        e.respHeaders = Http.redact(resp.headers().map(), Http.SKIP_RESPONSE);
        String ct = resp.headers().firstValue("content-type").orElse("");
        e.streaming = ct.contains("event-stream");
        Http.copyResponseHeaders(e.respHeaders, ex.getResponseHeaders());

        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        boolean clientGone = false;
        boolean noBody = "HEAD".equals(e.method) || e.status == 204 || e.status == 304;
        ex.sendResponseHeaders(e.status, noBody ? -1 : 0);
        OutputStream os = noBody ? OutputStream.nullOutputStream() : ex.getResponseBody();
        try (InputStream in = resp.body()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                e.chunks.add(new long[]{elapsedMs(t0), n});
                captured.write(buf, 0, n);
                if (!clientGone) {
                    try {
                        os.write(buf, 0, n);
                        os.flush();
                    } catch (IOException gone) {
                        clientGone = true; // keep draining so the recording is complete
                    }
                }
            }
        } catch (IOException readErr) {
            e.error = "upstream stream interrupted: " + readErr.getMessage();
        }
        if (clientGone && e.error == null) e.error = "client disconnected before response completed";
        try {
            os.close();
        } catch (IOException ignored) {
            // client already gone
        }
        e.respBody = store.objects.put(captured.toByteArray());
        e.durationMs = elapsedMs(t0);
    }

    protected static long elapsedMs(long since) {
        return (System.nanoTime() - since) / 1_000_000;
    }

    public static Map<String, String> childEnv(int port) {
        return Upstreams.env(port);
    }

}
