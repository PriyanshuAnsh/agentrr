package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;

/** Coarse identity of a request, used for fuzzy replay matching: endpoint + model + conversation depth. */
public record RequestShape(String method, String path, String model, int depth) {
    public static RequestShape of(String method, String pathAndQuery, byte[] body) {
        String p = pathAndQuery.contains("?") ? pathAndQuery.substring(0, pathAndQuery.indexOf('?')) : pathAndQuery;
        JsonNode n = Json.parse(body);
        String model = null;
        int depth = -1;
        if (n != null && n.isObject()) {
            model = Json.text(n, "model");
            JsonNode msgs = n.has("messages") ? n.get("messages") : n.get("input");
            if (msgs != null && msgs.isArray()) depth = msgs.size();
        }
        return new RequestShape(method, p, model, depth);
    }
}
