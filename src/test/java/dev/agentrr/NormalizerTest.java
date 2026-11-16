package dev.agentrr;

import dev.agentrr.core.JsonDiff;
import dev.agentrr.core.Normalizer;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NormalizerTest {
    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void volatileDetailsDoNotChangeTheKey() {
        Normalizer a = new Normalizer(Path.of("/work/a"), List.of());
        Normalizer c = new Normalizer(Path.of("/tmp/replay-x"), List.of());
        String r1 = """
                {"model":"m","metadata":{"user_id":"u1"},"system":"cwd /work/a, today 2026-11-16, session 3f2b9c1e-1111-4a4a-9b9b-0123456789ab",
                 "messages":[{"role":"user","content":"hi"}]}""";
        String r2 = """
                {"messages":[{"content":"hi","role":"user"}],"system":"cwd /tmp/replay-x, today 2026-12-01, session 00000000-2222-4b4b-8c8c-ba9876543210",
                 "model":"m","metadata":{"user_id":"u2"}}""";
        assertEquals(a.matchKey("POST", "/v1/messages", b(r1)), c.matchKey("POST", "/v1/messages?beta=true", b(r2)));
    }

    @Test
    void realChangesDoChangeTheKey() {
        Normalizer n = new Normalizer(Path.of("/w"), List.of());
        String r1 = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"fix bug\"}]}";
        String r2 = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"fix bugs\"}]}";
        assertNotEquals(n.matchKey("POST", "/v1/messages", b(r1)), n.matchKey("POST", "/v1/messages", b(r2)));
        JsonDiff.Difference d = JsonDiff.firstInRequests(n, b(r1), b(r2));
        assertNotNull(d);
        assertTrue(d.path().startsWith("$.messages[0].content"), d.toString());
    }

    @Test
    void userIgnorePatterns() {
        Normalizer n = new Normalizer(Path.of("/w"), List.of("commit [0-9a-f]{7}"));
        String r1 = "{\"system\":\"HEAD is commit abc1234\"}";
        String r2 = "{\"system\":\"HEAD is commit def5678\"}";
        assertNull(JsonDiff.firstInRequests(n, b(r1), b(r2)));
    }
}
