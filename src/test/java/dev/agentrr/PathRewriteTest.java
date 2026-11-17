package dev.agentrr;

import dev.agentrr.core.PathRewrite;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathRewriteTest {
    final PathRewrite rw = PathRewrite.of("/old/ws", Path.of("/new/ws"));

    static String delta(int i, String frag) {
        return "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":" + i
                + ",\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"" + frag.replace("\"", "\\\"") + "\"}}\n\n";
    }

    static String served(List<PathRewrite.Segment> segs) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        segs.forEach(s -> out.writeBytes(s.bytes()));
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void coalescesSplitToolInputInSse() {
        String sse = "event: message_start\ndata: {\"type\":\"message_start\"}\n\n"
                + "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"tool_use\",\"input\":{}}}\n\n"
                + delta(0, "{\"file_path\": \"/ol") + delta(0, "d/w") + delta(0, "s/a.py\"}")
                + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n";
        byte[] body = sse.getBytes(StandardCharsets.UTF_8);
        List<long[]> chunks = new ArrayList<>();
        chunks.add(new long[]{5, body.length});
        String out = served(rw.segments(body, chunks, true));
        assertTrue(out.contains("/new/ws/a.py"), out);
        assertFalse(out.contains("/ol"), out);
        assertTrue(out.endsWith("\"index\":0}\n\n"), "block stop stays last");
    }

    @Test
    void leavesUnrelatedStreamsByteIdentical() {
        String sse = delta(0, "{\"path\": \"rel/a.py\"}") + "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n";
        byte[] body = sse.getBytes(StandardCharsets.UTF_8);
        assertEquals(sse, served(rw.segments(body, List.<long[]>of(new long[]{1, body.length}), true)));
    }

    @Test
    void rewritesJsonToolInputsOnlyAtPathBoundaries() {
        String json = "{\"content\":[{\"type\":\"text\",\"text\":\"see /old/ws\"},"
                + "{\"type\":\"tool_use\",\"input\":{\"cmd\":\"cd /old/ws && ls /old/ws2\"}}]}";
        String out = served(rw.segments(json.getBytes(StandardCharsets.UTF_8), null, false));
        assertTrue(out.contains("cd /new/ws && ls /old/ws2"), out);
        assertTrue(out.contains("see /old/ws"), "prose is served verbatim: " + out);
    }

    @Test
    void inPlaceReplayIsANoOp() {
        assertFalse(PathRewrite.of("/same/dir", Path.of("/same/dir")).active());
    }
}
