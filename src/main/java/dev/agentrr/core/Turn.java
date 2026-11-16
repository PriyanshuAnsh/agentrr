package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Human-meaningful view of one model exchange: what the model saw last, what it said, which
 * tools it called and what it cost. Parses Anthropic Messages (SSE + JSON) and OpenAI Chat
 * Completions (SSE + JSON) responses.
 */
public class Turn {
    public record ToolCall(String name, String input) {
        public String brief() {
            JsonNode n = Json.parse(input == null ? "" : input);
            String arg = null;
            if (n != null && n.isObject()) {
                for (String k : List.of("file_path", "path", "command", "cmd", "pattern", "url", "query", "description")) {
                    if (n.hasNonNull(k)) {
                        arg = n.get(k).asText();
                        break;
                    }
                }
            }
            if (arg == null) return name;
            arg = arg.replace('\n', ' ');
            if (arg.length() > 48) arg = arg.substring(0, 45) + "...";
            return name + "(" + arg + ")";
        }
    }

    public String model;
    public String text = "";
    public int thinkingChars;
    public List<ToolCall> toolCalls = new ArrayList<>();
    public String stopReason;
    public long inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens;
    public String error;

    // request side
    public int messageCount;
    public String lastMessage = "";
    public boolean stream;

    public long totalInput() {
        return inputTokens + cacheReadTokens + cacheWriteTokens;
    }

    public Double cost() {
        return Pricing.cost(model, inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens);
    }

    public static Turn of(ObjectStore objects, Event e) {
        Turn t = new Turn();
        t.parseRequest(objects.get(e.reqBody));
        byte[] resp = objects.get(e.respBody);
        if (e.status >= 400 || e.error != null) {
            t.error = e.error != null ? e.error : errorMessage(resp, e.status);
            return t;
        }
        String ct = e.respHeaders == null ? "" : e.respHeaders.getOrDefault("content-type", "");
        boolean sse = e.streaming || ct.contains("event-stream");
        try {
            if (sse) t.parseSse(new String(resp, StandardCharsets.UTF_8));
            else t.parseJson(Json.parse(resp));
        } catch (RuntimeException ex) {
            t.error = "unparseable response: " + ex.getMessage();
        }
        return t;
    }

    static String errorMessage(byte[] resp, int status) {
        JsonNode n = Json.parse(resp);
        if (n != null && n.has("error")) {
            JsonNode err = n.get("error");
            String msg = err.isObject() ? Json.text(err, "message") : err.asText();
            if (msg != null) return "HTTP " + status + ": " + msg;
        }
        String s = new String(resp, StandardCharsets.UTF_8);
        return "HTTP " + status + (s.isBlank() ? "" : ": " + (s.length() > 200 ? s.substring(0, 200) : s));
    }

    // ---------------------------------------------------------------- request

    void parseRequest(byte[] body) {
        JsonNode req = Json.parse(body);
        if (req == null || !req.isObject()) return;
        model = Json.text(req, "model");
        stream = req.path("stream").asBoolean(false);
        JsonNode msgs = req.has("messages") ? req.get("messages") : req.get("input");
        if (msgs != null && msgs.isArray() && !msgs.isEmpty()) {
            messageCount = msgs.size();
            lastMessage = renderMessage(msgs.get(msgs.size() - 1));
        } else if (msgs != null && msgs.isTextual()) {
            messageCount = 1;
            lastMessage = msgs.asText();
        }
    }

    public static String renderMessage(JsonNode msg) {
        String role = Json.text(msg, "role");
        StringBuilder sb = new StringBuilder();
        if (role != null) sb.append('[').append(role).append("] ");
        JsonNode content = msg.get("content");
        if (content == null || content.isNull()) {
            if (msg.has("tool_calls")) sb.append("(tool calls)");
            if ("function_call_output".equals(Json.text(msg, "type"))) sb.append(Json.text(msg, "output"));
        } else if (content.isTextual()) {
            sb.append(content.asText());
        } else if (content.isArray()) {
            for (JsonNode block : content) {
                String type = Json.text(block, "type");
                if (type == null) continue;
                switch (type) {
                    case "text", "input_text", "output_text" -> sb.append(Json.text(block, "text")).append('\n');
                    case "tool_result" -> {
                        sb.append("<tool_result ").append(Json.text(block, "tool_use_id")).append(">\n");
                        JsonNode c = block.get("content");
                        if (c != null && c.isTextual()) sb.append(c.asText());
                        else if (c != null && c.isArray()) {
                            for (JsonNode cb : c) if (cb.has("text")) sb.append(cb.get("text").asText());
                        }
                        sb.append('\n');
                    }
                    case "tool_use" -> sb.append("<tool_use ").append(Json.text(block, "name")).append("> ")
                            .append(block.path("input").toString()).append('\n');
                    case "image" -> sb.append("<image>\n");
                    case "document" -> sb.append("<document>\n");
                    default -> sb.append('<').append(type).append(">\n");
                }
            }
        }
        return sb.toString().strip();
    }

    // ---------------------------------------------------------------- responses

    void parseJson(JsonNode r) {
        if (r == null) return;
        if (r.has("choices")) { // OpenAI chat completions
            if (r.hasNonNull("model")) model = r.get("model").asText();
            JsonNode choice = r.path("choices").path(0);
            JsonNode msg = choice.path("message");
            if (msg.hasNonNull("content")) text = msg.get("content").asText();
            for (JsonNode tc : msg.path("tool_calls")) {
                toolCalls.add(new ToolCall(tc.path("function").path("name").asText(), tc.path("function").path("arguments").asText()));
            }
            stopReason = Json.text(choice, "finish_reason");
            openAiUsage(r.get("usage"));
            return;
        }
        // Anthropic message
        if (r.hasNonNull("model")) model = r.get("model").asText();
        stopReason = Json.text(r, "stop_reason");
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : r.path("content")) {
            String type = Json.text(block, "type");
            if ("text".equals(type)) sb.append(Json.text(block, "text"));
            else if ("thinking".equals(type)) thinkingChars += block.path("thinking").asText("").length();
            else if ("tool_use".equals(type) || "server_tool_use".equals(type)) {
                toolCalls.add(new ToolCall(Json.text(block, "name"), block.path("input").toString()));
            }
        }
        text = sb.toString();
        anthropicUsage(r.get("usage"), true);
    }

    void parseSse(String body) {
        Map<Integer, StringBuilder> toolInputs = new TreeMap<>();
        Map<Integer, String> toolNames = new TreeMap<>();
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\n")) {
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).strip();
            if (data.isEmpty() || data.equals("[DONE]")) continue;
            JsonNode ev = Json.parse(data);
            if (ev == null) continue;
            if (ev.has("choices") || "chat.completion.chunk".equals(Json.text(ev, "object"))) {
                openAiChunk(ev, sb, toolNames, toolInputs);
                continue;
            }
            String type = Json.text(ev, "type");
            if (type == null) continue;
            switch (type) {
                case "message_start" -> {
                    JsonNode m = ev.path("message");
                    if (m.hasNonNull("model")) model = m.get("model").asText();
                    anthropicUsage(m.get("usage"), true);
                }
                case "content_block_start" -> {
                    JsonNode cb = ev.path("content_block");
                    int idx = ev.path("index").asInt();
                    String bt = Json.text(cb, "type");
                    if ("tool_use".equals(bt) || "server_tool_use".equals(bt)) {
                        toolNames.put(idx, Json.text(cb, "name"));
                        toolInputs.put(idx, new StringBuilder());
                    } else if ("text".equals(bt) && cb.hasNonNull("text")) {
                        sb.append(cb.get("text").asText());
                    }
                }
                case "content_block_delta" -> {
                    JsonNode d = ev.path("delta");
                    String dt = Json.text(d, "type");
                    if ("text_delta".equals(dt)) sb.append(Json.text(d, "text"));
                    else if ("thinking_delta".equals(dt)) thinkingChars += d.path("thinking").asText("").length();
                    else if ("input_json_delta".equals(dt)) {
                        toolInputs.computeIfAbsent(ev.path("index").asInt(), k -> new StringBuilder())
                                .append(d.path("partial_json").asText(""));
                    }
                }
                case "message_delta" -> {
                    if (ev.path("delta").hasNonNull("stop_reason")) stopReason = ev.path("delta").get("stop_reason").asText();
                    anthropicUsage(ev.get("usage"), false);
                }
                case "error" -> error = Json.text(ev.path("error"), "message");
                default -> { }
            }
        }
        text = sb.toString();
        for (var en : toolNames.entrySet()) {
            String in = toolInputs.getOrDefault(en.getKey(), new StringBuilder()).toString();
            toolCalls.add(new ToolCall(en.getValue(), in.isEmpty() ? "{}" : in));
        }
    }

    private void openAiChunk(JsonNode ev, StringBuilder sb, Map<Integer, String> names, Map<Integer, StringBuilder> inputs) {
        if (ev.hasNonNull("model")) model = ev.get("model").asText();
        JsonNode choice = ev.path("choices").path(0);
        JsonNode d = choice.path("delta");
        if (d.hasNonNull("content")) sb.append(d.get("content").asText());
        for (JsonNode tc : d.path("tool_calls")) {
            int idx = tc.path("index").asInt();
            JsonNode fn = tc.path("function");
            if (fn.hasNonNull("name")) names.put(idx, fn.get("name").asText());
            if (fn.hasNonNull("arguments")) inputs.computeIfAbsent(idx, k -> new StringBuilder()).append(fn.get("arguments").asText());
        }
        if (choice.hasNonNull("finish_reason")) stopReason = choice.get("finish_reason").asText();
        if (ev.hasNonNull("usage")) openAiUsage(ev.get("usage"));
    }

    private void anthropicUsage(JsonNode u, boolean includeInput) {
        if (u == null || !u.isObject()) return;
        if (includeInput || u.has("input_tokens")) {
            if (u.has("input_tokens")) inputTokens = u.get("input_tokens").asLong();
            if (u.has("cache_read_input_tokens")) cacheReadTokens = u.get("cache_read_input_tokens").asLong();
            if (u.has("cache_creation_input_tokens")) cacheWriteTokens = u.get("cache_creation_input_tokens").asLong();
        }
        if (u.has("output_tokens")) outputTokens = u.get("output_tokens").asLong();
    }

    private void openAiUsage(JsonNode u) {
        if (u == null || !u.isObject()) return;
        long cached = u.path("prompt_tokens_details").path("cached_tokens").asLong(0);
        inputTokens = u.path("prompt_tokens").asLong(0) - cached;
        cacheReadTokens = cached;
        outputTokens = u.path("completion_tokens").asLong(0);
    }

    /** One-line rendering of what the model did this turn. */
    public String actionSummary() {
        if (error != null) return "ERROR " + error;
        List<String> parts = new ArrayList<>();
        for (ToolCall tc : toolCalls) parts.add(tc.brief());
        if (parts.isEmpty()) {
            String s = text.strip().replace('\n', ' ');
            return s.isEmpty() ? "(" + (stopReason == null ? "no output" : stopReason) + ")"
                    : "\"" + (s.length() > 70 ? s.substring(0, 67) + "..." : s) + "\"";
        }
        return String.join(", ", parts);
    }
}
