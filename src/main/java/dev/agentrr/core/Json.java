package dev.agentrr.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** Shared Jackson configuration plus a canonical (key-sorted) JSON writer. */
public final class Json {
    public static final ObjectMapper M = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private Json() {}

    public static JsonNode parse(byte[] data) {
        try {
            return M.readTree(data);
        } catch (IOException e) {
            return null;
        }
    }

    public static JsonNode parse(String data) {
        try {
            return M.readTree(data);
        } catch (IOException e) {
            return null;
        }
    }

    public static String write(Object o) {
        try {
            return M.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static String pretty(Object o) {
        try {
            return M.writerWithDefaultPrettyPrinter().writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Recursively sorts object keys so semantically equal documents serialize identically. */
    public static JsonNode canonical(JsonNode node) {
        if (node == null) return null;
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            Collections.sort(names);
            ObjectNode out = M.createObjectNode();
            for (String n : names) out.set(n, canonical(node.get(n)));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = M.createArrayNode();
            for (Iterator<JsonNode> it = node.elements(); it.hasNext(); ) out.add(canonical(it.next()));
            return out;
        }
        return node;
    }

    public static String text(JsonNode n, String field) {
        if (n == null) return null;
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    public static long lng(JsonNode n, String field) {
        if (n == null) return 0;
        JsonNode v = n.get(field);
        return v == null || !v.isNumber() ? 0 : v.asLong();
    }
}
