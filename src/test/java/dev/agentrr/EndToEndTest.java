package dev.agentrr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentrr.core.Event;
import dev.agentrr.core.Json;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.PathRewrite;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;
import dev.agentrr.core.Turn;
import dev.agentrr.mock.MockAnthropic;
import dev.agentrr.proxy.Recorder;
import dev.agentrr.proxy.ReplayServer;
import dev.agentrr.proxy.Upstreams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full loop: a minimal Java agent talks to the scripted mock through the recording proxy,
 * then is replayed offline in a different directory.
 */
class EndToEndTest {
    static final String SCRIPT = """
            {"turns": [
              {"text": "Creating state file.", "tools": [{"name": "write_file", "input": {"path": "state.txt", "content": "good\\n"}}]},
              {"text": "Adding notes.", "tools": [{"name": "write_file", "input": {"path": "notes/a.md", "content": "# notes\\n"}}]},
              {"text": "Oops, breaking it.", "tools": [{"name": "write_file", "input": {"path": "state.txt", "content": "bad\\n"}}]},
              {"text": "Finished."}
            ]}""";

    @TempDir
    Path tmp;
    MockAnthropic mock;
    int mockPort;
    Store store;

    @BeforeEach
    void setUp() {
        mock = new MockAnthropic(Json.parse(SCRIPT), 0);
        mockPort = mock.start(0);
        store = new Store(tmp.resolve("store"));
    }

    @AfterEach
    void tearDown() {
        mock.stop();
    }

    /** Minimal agent: loop until end_turn, executing write_file tool calls in {@code ws}. */
    static void runAgent(int port, Path ws, String task, String system, boolean stream) throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        ArrayNode messages = Json.M.createArrayNode();
        messages.addObject().put("role", "user").put("content", task);
        for (int i = 0; i < 10; i++) {
            ObjectNode req = Json.M.createObjectNode().put("model", "claude-opus-5-5").put("max_tokens", 1000)
                    .put("stream", stream).put("system", system);
            req.set("messages", messages);
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/v1/messages"))
                    .header("content-type", "application/json").header("x-api-key", "sk-secret-test")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(req))).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode() + ": " + r.body());
            JsonNode content;
            String stop;
            if (stream) { // reuse the production SSE parser to rebuild the message
                ArrayNode blocks = Json.M.createArrayNode();
                Turn parsed = parseSse(r.body());
                if (!parsed.text.isEmpty()) blocks.addObject().put("type", "text").put("text", parsed.text);
                int k = 0;
                for (Turn.ToolCall tc : parsed.toolCalls) {
                    blocks.addObject().put("type", "tool_use").put("id", "toolu_mock_" + i + "_" + k++)
                            .put("name", tc.name()).set("input", Json.parse(tc.input()));
                }
                content = blocks;
                stop = parsed.stopReason;
            } else {
                JsonNode msg = Json.parse(r.body());
                content = msg.get("content");
                stop = msg.get("stop_reason").asText();
            }
            messages.addObject().put("role", "assistant").set("content", content);
            if (!"tool_use".equals(stop)) return;
            ArrayNode results = Json.M.createArrayNode();
            for (JsonNode b : content) {
                if (!"tool_use".equals(b.path("type").asText())) continue;
                Path f = ws.resolve(b.path("input").path("path").asText());
                Files.createDirectories(f.getParent());
                Files.writeString(f, b.path("input").path("content").asText());
                results.addObject().put("type", "tool_result").put("tool_use_id", b.get("id").asText()).put("content", "ok");
            }
            messages.addObject().put("role", "user").set("content", results);
        }
    }

    static Turn parseSse(String body) throws Exception {
        // Turn.parseSse is package-private; go through the public factory with a synthetic event.
        Path dir = Files.createTempDirectory("sse");
        dev.agentrr.core.ObjectStore os = new dev.agentrr.core.ObjectStore(dir);
        Event e = new Event();
        e.status = 200;
        e.streaming = true;
        e.reqBody = os.put("{}");
        e.respBody = os.put(body);
        return Turn.of(os, e);
    }

    RunMeta record(Path ws, String task, String system, boolean stream) throws Exception {
        RunMeta meta = new RunMeta();
        meta.id = store.newRunId();
        meta.mode = "record";
        meta.workspace = ws.toString();
        Snapshotter snap = new Snapshotter(ws, store.objects);
        meta.initialSnapshot = snap.snapshot();
        Upstreams up = new Upstreams("http://127.0.0.1:" + mockPort, null);
        meta.upstreams = up.toMap();
        Recorder rec = new Recorder(store, meta.id, snap, new Normalizer(ws, List.of()), up);
        int port = rec.start(0);
        try {
            runAgent(port, ws, task, system.replace("%WS%", ws.toString()), stream);
        } finally {
            rec.stop();
        }
        meta.exitCode = 0;
        meta.finalSnapshot = snap.snapshot();
        store.saveMeta(meta);
        return meta;
    }

    record ReplayResult(RunMeta meta, ReplayServer server, Exception agentError) {}

    ReplayResult replay(RunMeta src, String task, String system, boolean strict) throws Exception {
        return replay(src, task, system, strict, false);
    }

    ReplayResult replay(RunMeta src, String task, String system, boolean strict, boolean stream) throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("replay-" + System.nanoTime()));
        Snapshotter.materialize(store.objects, Tree.load(store.objects, src.initialSnapshot), ws, null);
        RunMeta meta = new RunMeta();
        meta.id = store.newRunId();
        meta.mode = "replay";
        meta.sourceRun = src.id;
        meta.workspace = ws.toString();
        Snapshotter snap = new Snapshotter(ws, store.objects);
        meta.initialSnapshot = snap.snapshot();
        ReplayServer server = new ReplayServer(store, meta.id, snap, new Normalizer(List.of(ws, Path.of(src.workspace)), List.of()),
                Upstreams.from(src.upstreams), store.loadEvents(src.id), strict, ReplayServer.OnMiss.ERROR, 0,
                PathRewrite.of(src.workspace, ws));
        int port = server.start(0);
        Exception err = null;
        try {
            runAgent(port, ws, task, system.replace("%WS%", ws.toString()), stream);
        } catch (IllegalStateException e) {
            err = e;
        } finally {
            server.stop();
        }
        meta.finalSnapshot = snap.snapshot();
        meta.replayStats = server.stats();
        store.saveMeta(meta);
        return new ReplayResult(meta, server, err);
    }

    @Test
    void recordsTurnsSnapshotsAndRedactsSecrets() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        Files.writeString(ws.resolve("README"), "hello\n");
        RunMeta meta = record(ws, "do the thing", "sys", true);

        List<Event> events = store.loadEvents(meta.id);
        assertEquals(4, events.size());
        Event first = events.getFirst();
        assertEquals("[redacted]", first.reqHeaders.get("x-api-key"));
        assertTrue(first.streaming);
        assertTrue(first.chunks.size() > 3, "SSE should arrive as multiple chunks");
        String raw = new String(Files.readAllBytes(store.runDir(meta.id).resolve("events.jsonl")));
        assertFalse(raw.contains("sk-secret-test"), "API key must never reach disk");

        List<Timeline.Step> steps = Timeline.build(store, meta, events);
        assertEquals(List.of("write_file(state.txt)"), steps.get(0).turn().toolCalls.stream().map(Turn.ToolCall::brief).toList());
        assertEquals(List.of("A state.txt"), steps.get(0).changes().stream().map(c -> c.type() + " " + c.path()).toList());
        assertEquals(List.of("A notes/a.md"), steps.get(1).changes().stream().map(c -> c.type() + " " + c.path()).toList());
        assertEquals(List.of("M state.txt"), steps.get(2).changes().stream().map(c -> c.type() + " " + c.path()).toList());
        assertEquals("end_turn", steps.get(3).turn().stopReason);
        assertTrue(steps.get(0).turn().outputTokens > 0);
        assertNotNull(steps.get(0).turn().cost());
    }

    @Test
    void replayIsDeterministicFromAnotherDirectory() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        RunMeta src = record(ws, "do the thing", "you work in %WS% on 2026-11-16", false);
        mock.stop(); // replay must not need the upstream

        ReplayResult r = replay(src, "do the thing", "you work in %WS% on 2026-12-24", true);
        assertEquals(null, r.agentError());
        assertEquals(Map.of("exact", 4, "fuzzy", 0, "live", 0, "miss", 0), r.meta().replayStats);
        assertEquals(src.finalSnapshot, r.meta().finalSnapshot, "replayed workspace must be byte-identical");
    }

    @Test
    void fuzzyMatchingAbsorbsEnvironmentDrift() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        RunMeta src = record(ws, "do the thing", "git HEAD a1b2c3d", false);

        ReplayResult strict = replay(src, "do the thing", "git HEAD 9f8e7d6", true);
        assertNotNull(strict.agentError(), "strict replay must refuse a drifted request");
        assertEquals(1, strict.meta().replayStats.get("miss"));
        assertTrue(strict.server().misses().getFirst().reason().contains("$.system"), strict.server().misses().getFirst().reason());

        ReplayResult loose = replay(src, "do the thing", "git HEAD 9f8e7d6", false);
        assertEquals(null, loose.agentError());
        assertEquals(4, loose.meta().replayStats.get("fuzzy"));
        assertEquals(src.finalSnapshot, loose.meta().finalSnapshot);
    }

    @Test
    void replayRetargetsAbsoluteToolPathsAndNeverTouchesTheOriginal() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        // Like Claude Code: tool inputs carry absolute paths into the workspace (streamed in fragments).
        String script = """
                {"turns": [
                  {"text": "Writing.", "tools": [{"name": "write_file", "input": {"path": "%s/out/state.txt", "content": "v1\\n"}}]},
                  {"text": "Done."}
                ]}""".formatted(ws);
        mock.stop();
        mock = new MockAnthropic(Json.parse(script), 0);
        mockPort = mock.start(0);
        RunMeta src = record(ws, "go", "work in %WS%", true);
        Path original = ws.resolve("out/state.txt");
        assertEquals("v1\n", Files.readString(original));
        Files.writeString(original, "untouched\n");
        mock.stop();

        ReplayResult r = replay(src, "go", "work in %WS%", true, true);
        assertEquals(null, r.agentError());
        assertEquals(2, r.meta().replayStats.get("exact"));
        assertEquals("untouched\n", Files.readString(original), "replay must not write into the recorded workspace");
        assertEquals(src.finalSnapshot, r.meta().finalSnapshot, "replay must write into its own workdir");
    }

    @Test
    void bisectFindsTheTurnThatBrokeTheCheck() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        RunMeta src = record(ws, "do the thing", "sys", false);
        System.setProperty("agentrr.home", store.root().toString());
        try {
            java.io.PrintStream orig = System.out;
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            System.setOut(new java.io.PrintStream(buf, true));
            int code;
            try {
                code = Main.run(new String[]{"bisect", src.id, "--check", "grep -q good state.txt"});
            } finally {
                System.setOut(orig);
            }
            assertEquals(1, code, "bisect exits 1 when it finds a culprit");
            assertTrue(buf.toString().contains("First bad turn: #3"), buf.toString());
            buf.reset();
            System.setOut(new java.io.PrintStream(buf, true));
            try { // the same run read the other way round: which turn made "bad" appear?
                code = Main.run(new String[]{"bisect", src.id, "--check", "grep -q bad state.txt"});
            } finally {
                System.setOut(orig);
            }
            assertEquals(0, code, "a fix is not a failure");
            assertTrue(buf.toString().contains("First fixing turn: #3"), buf.toString());
            code = Main.run(new String[]{"diff", src.id, src.id});
            assertEquals(0, code, "a run is equivalent to itself");
            Path html = tmp.resolve("r.html");
            assertEquals(0, Main.run(new String[]{"view", src.id, "-o", html.toString()}));
            assertTrue(Files.readString(html).contains("write_file"));
        } finally {
            System.clearProperty("agentrr.home");
        }
    }
}
