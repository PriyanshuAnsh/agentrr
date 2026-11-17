package dev.agentrr.proxy;

import com.sun.net.httpserver.HttpExchange;
import dev.agentrr.core.Event;
import dev.agentrr.core.JsonDiff;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.PathRewrite;
import dev.agentrr.core.RequestShape;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Serves a recorded run back to the agent. Matching, in order:
 * <ol>
 *   <li><b>exact</b>: normalized request body equals a recorded one (first unconsumed, in record order)</li>
 *   <li><b>fuzzy</b>: same endpoint, model and conversation depth (skipped with --strict). Absorbs
 *       harmless drift such as a system prompt that embeds git status.</li>
 *   <li>otherwise <b>live</b> (forward upstream, if --on-miss live) or <b>miss</b> (error to the agent)</li>
 * </ol>
 * The replay is itself recorded as a new run, so {@code agentrr diff <original> <replay>}
 * shows exactly where behavior diverged.
 */
public class ReplayServer extends Recorder {
    public enum OnMiss { ERROR, LIVE }

    public record Miss(int seq, String reason) {}

    private final List<Event> source;
    private final Map<Integer, RequestShape> shapes = new HashMap<>();
    private final Set<Integer> consumed = new HashSet<>();
    private final boolean strict;
    private final OnMiss onMiss;
    private final double speed;
    private final PathRewrite rewrite;
    private final Map<String, Integer> stats = new LinkedHashMap<>();
    private final List<Miss> misses = Collections.synchronizedList(new ArrayList<>());

    public ReplayServer(Store store, String runId, Snapshotter snapshotter, Normalizer normalizer, Upstreams upstreams,
                        List<Event> source, boolean strict, OnMiss onMiss, double speed, PathRewrite rewrite) {
        super(store, runId, snapshotter, normalizer, upstreams);
        this.rewrite = rewrite;
        this.source = source;
        this.strict = strict;
        this.onMiss = onMiss;
        this.speed = speed;
        for (Event e : source) shapes.put(e.seq, RequestShape.of(e.method, e.path, store.objects.get(e.reqBody)));
        for (String k : List.of("exact", "fuzzy", "live", "miss")) stats.put(k, 0);
    }

    @Override
    protected void exchange(HttpExchange ex) throws IOException {
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            Event e = begin(ex, body);
            Event src;
            String how;
            synchronized (this) {
                src = findExact(e.matchKey);
                how = "exact";
                if (src == null && !strict) {
                    src = findFuzzy(RequestShape.of(e.method, e.path, body));
                    how = "fuzzy";
                }
                if (src != null) consumed.add(src.seq);
            }
            if (src != null) {
                e.replay = how;
                e.sourceSeq = src.seq;
                serve(ex, src, e);
            } else if (onMiss == OnMiss.LIVE) {
                e.replay = "live";
                forward(ex, body, e);
            } else {
                e.replay = "miss";
                e.status = 400;
                e.error = explainMiss(e, body);
                e.respBody = store.objects.put(new byte[0]);
                misses.add(new Miss(e.seq, e.error));
                Http.sendJsonError(ex, 400, "invalid_request_error", "agentrr replay miss: " + e.error);
            }
            synchronized (this) {
                stats.merge(e.replay, 1, Integer::sum);
            }
            store.appendEvent(runId, e);
        }
    }

    private Event findExact(String key) {
        for (Event s : source) if (!consumed.contains(s.seq) && s.matchKey.equals(key)) return s;
        return null;
    }

    private Event findFuzzy(RequestShape shape) {
        for (Event s : source) {
            if (consumed.contains(s.seq)) continue;
            RequestShape r = shapes.get(s.seq);
            if (r.method().equals(shape.method()) && r.path().equals(shape.path())
                    && java.util.Objects.equals(r.model(), shape.model()) && r.depth() == shape.depth()) {
                return s;
            }
        }
        return null;
    }

    /** Points at the recorded request this one most likely corresponds to, and where they differ. */
    private String explainMiss(Event e, byte[] body) {
        Event expected = null;
        synchronized (this) {
            for (Event s : source) {
                if (!consumed.contains(s.seq) && s.path.equals(e.path)) {
                    expected = s;
                    break;
                }
            }
        }
        if (expected == null) return "no unconsumed recorded request for " + e.method + " " + e.path
                + " (the replayed agent made more calls than the recording)";
        byte[] recorded = store.objects.get(expected.reqBody);
        JsonDiff.Difference d = JsonDiff.firstInRequests(normalizer, recorded, body);
        if (d == null) { // equal under this normalizer but not the recording's: show the raw difference
            var a = dev.agentrr.core.Json.parse(recorded);
            var b = dev.agentrr.core.Json.parse(body);
            if (a != null && b != null) d = JsonDiff.first(a, b);
        }
        return "diverged from recorded #" + expected.seq + (d == null ? "" : " at " + d);
    }

    private void serve(HttpExchange ex, Event src, Event e) throws IOException {
        long t0 = System.nanoTime();
        e.status = src.status;
        e.respHeaders = src.respHeaders;
        e.streaming = src.streaming;
        e.error = src.error;
        byte[] recorded = store.objects.get(src.respBody);
        List<PathRewrite.Segment> segs = rewrite.segments(recorded, src.chunks, src.streaming);
        int total = 0;
        for (PathRewrite.Segment s : segs) total += s.bytes().length;
        if (!rewrite.active()) {
            e.respBody = src.respBody;
            e.chunks = src.chunks;
        } else { // record what was actually served (content-addressed: unchanged bodies dedupe)
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream(total);
            List<long[]> chunks = new ArrayList<>();
            for (PathRewrite.Segment s : segs) {
                all.writeBytes(s.bytes());
                chunks.add(new long[]{s.atMs(), s.bytes().length});
            }
            e.respBody = store.objects.put(all.toByteArray());
            e.chunks = src.chunks == null || src.chunks.isEmpty() ? src.chunks : chunks;
        }
        if (src.respHeaders != null) Http.copyResponseHeaders(src.respHeaders, ex.getResponseHeaders());
        ex.getResponseHeaders().set("x-agentrr-replay", e.replay + "; source=" + src.seq);
        boolean noBody = "HEAD".equals(e.method) || e.status == 204 || e.status == 304;
        ex.sendResponseHeaders(e.status, noBody || total == 0 ? -1 : total);
        if (noBody || total == 0) {
            e.durationMs = elapsedMs(t0);
            return;
        }
        try (OutputStream os = ex.getResponseBody()) {
            for (PathRewrite.Segment s : segs) {
                if (speed > 0) {
                    long wait = (long) (s.atMs() / speed) - elapsedMs(t0);
                    if (wait > 0) sleep(wait);
                }
                os.write(s.bytes());
                os.flush();
            }
        }
        e.durationMs = elapsedMs(t0);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    public synchronized Map<String, Integer> stats() {
        return new LinkedHashMap<>(stats);
    }

    public List<Miss> misses() {
        return List.copyOf(misses);
    }

    /** Recorded model turns the replayed agent never asked for. */
    public synchronized int unconsumedLlm() {
        int n = 0;
        for (Event s : source) if (s.isLlm() && !consumed.contains(s.seq)) n++;
        return n;
    }
}
