package dev.agentrr.mock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentrr.cli.Args;
import dev.agentrr.core.CliException;
import dev.agentrr.core.Json;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * A scripted stand-in for the Anthropic Messages API, for demos and tests. Stateless: the
 * response for a request is script.turns[number of assistant messages in the request], so
 * the same conversation always gets the same answer. Speaks both SSE and plain JSON.
 *
 * <pre>{"model": "claude-opus-5-5", "turns": [
 *   {"text": "I'll create the file.", "tools": [{"name": "write_file", "input": {"path": "a.py", "content": "..."}}]},
 *   {"text": "Done."}
 * ]}</pre>
 */
public final class MockAnthropic {
    private final JsonNode script;
    private final int chunkDelayMs;
    private HttpServer server;

    public MockAnthropic(JsonNode script, int chunkDelayMs) {
        this.script = script;
        this.chunkDelayMs = chunkDelayMs;
    }

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("help"), Set.of("script", "port", "delay"));
        if (a.flag("help") || a.opt("script") == null) {
            System.out.println("Usage: agentrr mock --script <turns.json> [--port 4010] [--delay ms-per-chunk]");
            return a.flag("help") ? 0 : 2;
        }
        JsonNode script;
        try {
            script = Json.M.readTree(Files.readAllBytes(Path.of(a.opt("script"))));
        } catch (IOException e) {
            throw new CliException("cannot read script: " + e.getMessage());
        }
        MockAnthropic m = new MockAnthropic(script, a.intOpt("delay", 15));
        int port = m.start(a.intOpt("port", 4010));
        System.err.println("mock Anthropic API on http://127.0.0.1:" + port + " (" + script.path("turns").size() + " scripted turns)");
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    public int start(int port) {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            byte[] body = ex.getRequestBody().readAllBytes();
            if (!ex.getRequestURI().getPath().endsWith("/v1/messages") || !"POST".equals(ex.getRequestMethod())) {
                send(ex, 404, "application/json", "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"mock only serves POST /v1/messages\"}}");
                return;
            }
            JsonNode req = Json.parse(body);
            if (req == null) {
                send(ex, 400, "application/json", "{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",\"message\":\"bad json\"}}");
                return;
            }
            int turn = 0;
            for (JsonNode m : req.path("messages")) if ("assistant".equals(Json.text(m, "role"))) turn++;
            JsonNode turns = script.path("turns");
            JsonNode t = turn < turns.size() ? turns.get(turn) : Json.M.createObjectNode().put("text", "Done.");
            String model = req.path("model").asText(script.path("model").asText("claude-opus-5-5"));
            long inTok = Math.max(1, body.length / 4);
            ArrayNode content = Json.M.createArrayNode();
            String text = t.path("text").asText("");
            if (!text.isEmpty()) content.addObject().put("type", "text").put("text", text);
            int i = 0;
            for (JsonNode tool : t.path("tools")) {
                content.addObject().put("type", "tool_use").put("id", "toolu_mock_" + turn + "_" + i++)
                        .put("name", tool.path("name").asText()).set("input", tool.path("input"));
            }
            String stop = t.path("tools").isEmpty() ? "end_turn" : "tool_use";
            long outTok = Math.max(1, Json.write(content).length() / 4);
            String msgId = "msg_mock_" + turn;

            if (req.path("stream").asBoolean(false)) {
                ex.getResponseHeaders().set("content-type", "text/event-stream");
                ex.getResponseHeaders().set("request-id", "req_mock_" + turn);
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    ObjectNode start = Json.M.createObjectNode().put("type", "message_start");
                    ObjectNode msg = start.putObject("message").put("id", msgId).put("type", "message").put("role", "assistant").put("model", model);
                    msg.putArray("content");
                    msg.putNull("stop_reason");
                    msg.putObject("usage").put("input_tokens", inTok).put("cache_read_input_tokens", 0)
                            .put("cache_creation_input_tokens", 0).put("output_tokens", 1);
                    sse(os, "message_start", start);
                    int idx = 0;
                    for (JsonNode block : content) {
                        ObjectNode cbs = Json.M.createObjectNode().put("type", "content_block_start").put("index", idx);
                        if ("text".equals(block.path("type").asText())) {
                            cbs.putObject("content_block").put("type", "text").put("text", "");
                            sse(os, "content_block_start", cbs);
                            for (String piece : pieces(block.path("text").asText(), 24)) {
                                ObjectNode d = Json.M.createObjectNode().put("type", "content_block_delta").put("index", idx);
                                d.putObject("delta").put("type", "text_delta").put("text", piece);
                                sse(os, "content_block_delta", d);
                            }
                        } else {
                            ObjectNode cb = cbs.putObject("content_block").put("type", "tool_use")
                                    .put("id", block.path("id").asText()).put("name", block.path("name").asText());
                            cb.putObject("input");
                            sse(os, "content_block_start", cbs);
                            for (String piece : pieces(block.path("input").toString(), 64)) {
                                ObjectNode d = Json.M.createObjectNode().put("type", "content_block_delta").put("index", idx);
                                d.putObject("delta").put("type", "input_json_delta").put("partial_json", piece);
                                sse(os, "content_block_delta", d);
                            }
                        }
                        sse(os, "content_block_stop", Json.M.createObjectNode().put("type", "content_block_stop").put("index", idx));
                        idx++;
                    }
                    ObjectNode md = Json.M.createObjectNode().put("type", "message_delta");
                    md.putObject("delta").put("stop_reason", stop).putNull("stop_sequence");
                    md.putObject("usage").put("output_tokens", outTok);
                    sse(os, "message_delta", md);
                    sse(os, "message_stop", Json.M.createObjectNode().put("type", "message_stop"));
                }
            } else {
                ObjectNode msg = Json.M.createObjectNode().put("id", msgId).put("type", "message").put("role", "assistant").put("model", model);
                msg.set("content", content);
                msg.put("stop_reason", stop);
                msg.putNull("stop_sequence");
                msg.putObject("usage").put("input_tokens", inTok).put("output_tokens", outTok)
                        .put("cache_read_input_tokens", 0).put("cache_creation_input_tokens", 0);
                send(ex, 200, "application/json", Json.write(msg));
            }
        }
    }

    private void sse(OutputStream os, String event, JsonNode data) throws IOException {
        os.write(("event: " + event + "\ndata: " + Json.write(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
        if (chunkDelayMs > 0) {
            try {
                Thread.sleep(chunkDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static java.util.List<String> pieces(String s, int n) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < s.length(); i += n) out.add(s.substring(i, Math.min(s.length(), i + n)));
        if (out.isEmpty()) out.add("");
        return out;
    }

    private static void send(HttpExchange ex, int status, String ct, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("content-type", ct);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }
}
