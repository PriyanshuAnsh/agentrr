package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Re-targets recorded tool calls at the replay workspace.
 * <p>
 * Agents such as Claude Code put absolute paths in tool inputs ({@code Edit(/home/me/app/x.py)}).
 * Served verbatim during a replay in another directory, those calls would read and write the
 * <em>original</em> project. This rewrites the recorded workspace path to the replay workdir in
 * tool inputs, both in JSON responses and in SSE streams, where a path is usually split across many
 * {@code input_json_delta} fragments: those are coalesced into one delta per tool call before
 * rewriting, keeping the timing of the last fragment. Prose and thinking blocks are served verbatim
 * (thinking is signed and must not change); the replay normalizer maps both paths to {@code <WS>}.
 */
public final class PathRewrite {
    public record Segment(long atMs, byte[] bytes) {}

    private static final PathRewrite NONE = new PathRewrite(null, null);

    private final Pattern from;
    private final String to;

    private PathRewrite(Pattern from, String to) {
        this.from = from;
        this.to = to;
    }

    public static PathRewrite none() {
        return NONE;
    }

    public static PathRewrite of(String recordedWorkspace, Path replayWorkspace) {
        if (recordedWorkspace == null || recordedWorkspace.isBlank()) return NONE;
        Set<String> src = Normalizer.pathVariants(Path.of(recordedWorkspace));
        src.removeAll(Normalizer.pathVariants(replayWorkspace)); // in-place replay: nothing to do
        if (src.isEmpty()) return NONE;
        String alt = src.stream().sorted(Comparator.comparingInt(String::length).reversed())
                .map(Pattern::quote).collect(Collectors.joining("|"));
        // Boundary: don't turn /work/app2 into <replay>2 when the recording was in /work/app.
        return new PathRewrite(Pattern.compile("(?:" + alt + ")(?![\\w.-])"), replayWorkspace.toString());
    }

    public boolean active() {
        return from != null;
    }

    public String apply(String s) {
        if (from == null || s == null) return s;
        Matcher m = from.matcher(s);
        return m.find() ? m.replaceAll(Matcher.quoteReplacement(to)) : s;
    }

    /**
     * The bytes to serve for a recorded response, with their send times (ms from the start of
     * the response). Without rewriting this is just the recorded chunking.
     */
    public List<Segment> segments(byte[] body, List<long[]> chunks, boolean streaming) {
        if (active() && streaming && looksLikeSse(body)) return merge(rewriteSse(body, chunks));
        if (active() && !streaming) body = rewriteJson(body);
        return recorded(body, chunks);
    }

    static List<Segment> recorded(byte[] body, List<long[]> chunks) {
        List<Segment> out = new ArrayList<>();
        if (chunks == null || chunks.isEmpty()) {
            out.add(new Segment(0, body));
            return out;
        }
        int pos = 0;
        long t = 0;
        for (long[] c : chunks) {
            int len = (int) Math.min(c[1], body.length - pos);
            if (len <= 0) break;
            t = c[0];
            out.add(new Segment(t, slice(body, pos, pos + len)));
            pos += len;
        }
        if (pos < body.length) out.add(new Segment(t, slice(body, pos, body.length)));
        return out;
    }

    /** Rewrites tool inputs in a non-streaming Anthropic or OpenAI response. */
    public byte[] rewriteJson(byte[] body) {
        JsonNode root = Json.parse(body);
        if (root == null || !root.isObject()) return body;
        boolean changed = false;
        for (JsonNode b : root.path("content")) { // Anthropic Messages
            if (b.isObject() && b.has("input") && b.path("type").asText().endsWith("tool_use")) {
                changed |= rewriteField((ObjectNode) b, "input");
            }
        }
        for (JsonNode c : root.path("choices")) { // OpenAI Chat Completions
            for (JsonNode tc : c.path("message").path("tool_calls")) {
                if (tc.path("function").isObject()) changed |= rewriteField((ObjectNode) tc.get("function"), "arguments");
            }
        }
        for (JsonNode o : root.path("output")) { // OpenAI Responses
            if (o.isObject() && o.has("arguments")) changed |= rewriteField((ObjectNode) o, "arguments");
        }
        return changed ? Json.write(root).getBytes(StandardCharsets.UTF_8) : body;
    }

    private boolean rewriteField(ObjectNode parent, String field) {
        JsonNode v = parent.get(field);
        if (v == null) return false;
        if (v.isTextual()) {
            String r = apply(v.asText());
            if (r.equals(v.asText())) return false;
            parent.put(field, r);
            return true;
        }
        String before = Json.write(v);
        String after = apply(before);
        if (after.equals(before)) return false;
        JsonNode parsed = Json.parse(after.getBytes(StandardCharsets.UTF_8));
        if (parsed == null) return false;
        parent.set(field, parsed);
        return true;
    }

    private static boolean looksLikeSse(byte[] body) {
        String head = new String(body, 0, Math.min(body.length, 64), StandardCharsets.UTF_8).stripLeading();
        return head.startsWith("event:") || head.startsWith("data:") || head.startsWith(":");
    }

    /** Pending input_json_delta fragments of one content block. */
    private static final class Pending {
        final List<Segment> raw = new ArrayList<>();
        final StringBuilder json = new StringBuilder();
        long lastAt;
    }

    List<Segment> rewriteSse(byte[] body, List<long[]> chunks) {
        long[] ends = new long[chunks == null ? 0 : chunks.size()];
        long[] times = new long[ends.length];
        long acc = 0;
        for (int i = 0; i < ends.length; i++) {
            acc += chunks.get(i)[1];
            ends[i] = acc;
            times[i] = chunks.get(i)[0];
        }
        List<Segment> out = new ArrayList<>();
        Map<Integer, Pending> pending = new HashMap<>();
        int start = 0;
        while (start < body.length) {
            int end = eventEnd(body, start);
            byte[] raw = slice(body, start, end);
            long at = timeAt(ends, times, end);
            start = end;

            JsonNode data = dataOf(raw);
            String type = data == null ? "" : data.path("type").asText();
            int index = data == null ? -1 : data.path("index").asInt(-1);
            if ("content_block_delta".equals(type) && "input_json_delta".equals(data.path("delta").path("type").asText())) {
                Pending p = pending.computeIfAbsent(index, k -> new Pending());
                p.raw.add(new Segment(at, raw));
                p.json.append(data.path("delta").path("partial_json").asText());
                p.lastAt = at;
                continue;
            }
            if ("content_block_stop".equals(type) && pending.containsKey(index)) flush(index, pending.remove(index), out);
            out.add(new Segment(at, raw));
        }
        for (var en : pending.entrySet()) flush(en.getKey(), en.getValue(), out); // truncated stream
        return out;
    }

    private void flush(int index, Pending p, List<Segment> out) {
        String json = p.json.toString();
        String rewritten = apply(json);
        if (rewritten.equals(json)) {
            out.addAll(p.raw); // nothing to change: keep original fragments and pacing
            return;
        }
        ObjectNode d = Json.M.createObjectNode().put("type", "content_block_delta").put("index", index);
        d.putObject("delta").put("type", "input_json_delta").put("partial_json", rewritten);
        String ev = "event: content_block_delta\ndata: " + Json.write(d) + "\n\n";
        out.add(new Segment(p.lastAt, ev.getBytes(StandardCharsets.UTF_8)));
    }

    /** Exclusive end of the SSE event starting at {@code from}, including its blank-line terminator. */
    private static int eventEnd(byte[] b, int from) {
        for (int i = from; i < b.length; i++) {
            if (b[i] != '\n') continue;
            int j = i + 1;
            if (j < b.length && b[j] == '\r') j++;
            if (j < b.length && b[j] == '\n') return j + 1;
        }
        return b.length;
    }

    private static JsonNode dataOf(byte[] event) {
        String s = new String(event, StandardCharsets.UTF_8);
        StringBuilder data = new StringBuilder();
        for (String line : s.split("\r?\n")) {
            if (line.startsWith("data:")) data.append(line.substring(5).stripLeading());
        }
        if (data.isEmpty()) return null;
        JsonNode n = Json.parse(data.toString().getBytes(StandardCharsets.UTF_8));
        return n != null && n.isObject() ? n : null;
    }

    private static long timeAt(long[] ends, long[] times, long offset) {
        for (int i = 0; i < ends.length; i++) if (ends[i] >= offset) return times[i];
        return times.length == 0 ? 0 : times[times.length - 1];
    }

    /** Joins consecutive segments that are due at the same time (fewer, larger writes). */
    private static List<Segment> merge(List<Segment> in) {
        List<Segment> out = new ArrayList<>();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        long at = -1;
        for (Segment s : in) {
            if (s.atMs() != at && buf.size() > 0) {
                out.add(new Segment(at, buf.toByteArray()));
                buf.reset();
            }
            at = s.atMs();
            buf.writeBytes(s.bytes());
        }
        if (buf.size() > 0) out.add(new Segment(at, buf.toByteArray()));
        return out;
    }

    private static byte[] slice(byte[] b, int from, int to) {
        return java.util.Arrays.copyOfRange(b, from, to);
    }
}
