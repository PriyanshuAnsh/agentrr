package dev.agentrr.proxy;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executors;

final class Http {
    /** Never forwarded: hop-by-hop, set by the HTTP client itself, or would break body handling. */
    static final Set<String> SKIP_REQUEST = Set.of("host", "connection", "content-length", "expect", "upgrade",
            "transfer-encoding", "keep-alive", "proxy-connection", "te", "trailer", "accept-encoding",
            "http2-settings", "date", "from", "via", "warning");
    static final Set<String> SKIP_RESPONSE = Set.of("connection", "content-length", "transfer-encoding",
            "keep-alive", "content-encoding", "date", ":status");
    /** Never written to disk. */
    static final Set<String> SECRET = Set.of("x-api-key", "authorization", "cookie", "set-cookie",
            "proxy-authorization", "openai-organization", "openai-project", "x-goog-api-key");

    private Http() {}

    static HttpServer start(int port, HttpHandler handler) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64);
            server.createContext("/", handler);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot bind 127.0.0.1:" + port, e);
        }
    }

    static Map<String, String> redact(Map<String, List<String>> headers, Set<String> skip) {
        Map<String, String> out = new TreeMap<>();
        headers.forEach((k, v) -> {
            if (k == null) return;
            String lk = k.toLowerCase(Locale.ROOT);
            if (skip.contains(lk)) return;
            out.put(lk, SECRET.contains(lk) ? "[redacted]" : String.join(", ", v));
        });
        return out;
    }

    static void sendJsonError(HttpExchange ex, int status, String type, String message) throws IOException {
        String body = "{\"type\":\"error\",\"error\":{\"type\":\"" + type + "\",\"message\":"
                + dev.agentrr.core.Json.write(message) + "}}";
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("content-type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    static void copyResponseHeaders(Map<String, String> from, Headers to) {
        from.forEach((k, v) -> {
            if (!SKIP_RESPONSE.contains(k) && !SECRET.contains(k)) to.set(k, v);
        });
    }
}
