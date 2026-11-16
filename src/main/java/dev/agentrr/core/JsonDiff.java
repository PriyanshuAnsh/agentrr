package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;

/** Locates the first point where two JSON documents differ, as a readable path. */
public final class JsonDiff {
    public record Difference(String path, String left, String right) {
        @Override
        public String toString() {
            return path + ": " + left + "  ≠  " + right;
        }
    }

    private JsonDiff() {}

    public static Difference first(JsonNode a, JsonNode b) {
        return walk("$", a, b);
    }

    /** Compares two raw request bodies after normalization. Null if they normalize identically. */
    public static Difference firstInRequests(Normalizer norm, byte[] a, byte[] b) {
        JsonNode na = Json.parse(norm.normalizeBody(a));
        JsonNode nb = Json.parse(norm.normalizeBody(b));
        if (na == null || nb == null) {
            String sa = norm.normalizeBody(a), sb = norm.normalizeBody(b);
            return sa.equals(sb) ? null : new Difference("$", snippet(sa), snippet(sb));
        }
        return first(na, nb);
    }

    private static Difference walk(String path, JsonNode a, JsonNode b) {
        if (a == null || b == null) {
            if (a == b) return null;
            return new Difference(path, a == null ? "(absent)" : snippet(a.toString()), b == null ? "(absent)" : snippet(b.toString()));
        }
        if (a.getNodeType() != b.getNodeType()) return new Difference(path, snippet(a.toString()), snippet(b.toString()));
        if (a.isObject()) {
            TreeSet<String> keys = new TreeSet<>();
            a.fieldNames().forEachRemaining(keys::add);
            b.fieldNames().forEachRemaining(keys::add);
            for (String k : keys) {
                Difference d = walk(path + "." + k, a.get(k), b.get(k));
                if (d != null) return d;
            }
            return null;
        }
        if (a.isArray()) {
            List<JsonNode> la = list(a), lb = list(b);
            for (int i = 0; i < Math.min(la.size(), lb.size()); i++) {
                Difference d = walk(path + "[" + i + "]", la.get(i), lb.get(i));
                if (d != null) return d;
            }
            if (la.size() != lb.size()) {
                return new Difference(path + ".length", String.valueOf(la.size()), String.valueOf(lb.size()));
            }
            return null;
        }
        if (a.equals(b)) return null;
        String sa = a.isTextual() ? a.asText() : a.toString();
        String sb = b.isTextual() ? b.asText() : b.toString();
        int i = 0;
        while (i < Math.min(sa.length(), sb.length()) && sa.charAt(i) == sb.charAt(i)) i++;
        int from = Math.max(0, i - 20);
        return new Difference(path + (i > 0 ? " @char " + i : ""), quote(window(sa, from)), quote(window(sb, from)));
    }

    private static String window(String s, int from) {
        String w = s.substring(Math.min(from, s.length()));
        return (from > 0 ? "…" : "") + (w.length() > 80 ? w.substring(0, 80) + "…" : w);
    }

    private static String quote(String s) {
        return "\"" + s.replace("\n", "\\n") + "\"";
    }

    private static String snippet(String s) {
        s = s.replace("\n", "\\n");
        return s.length() > 100 ? s.substring(0, 100) + "…" : s;
    }

    private static List<JsonNode> list(JsonNode arr) {
        List<JsonNode> out = new ArrayList<>();
        for (Iterator<JsonNode> it = arr.elements(); it.hasNext(); ) out.add(it.next());
        return out;
    }
}
