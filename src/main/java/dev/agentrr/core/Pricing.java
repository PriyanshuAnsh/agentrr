package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Cost estimates in USD per million tokens. Built-in table covers Anthropic first-party
 * list prices (as of 2026-11); override or extend via .agentrr/pricing.json:
 * <pre>{"gpt-x": {"input": 1.0, "output": 4.0, "cacheRead": 0.1, "cacheWrite": 1.25}}</pre>
 * Unknown models report no cost rather than a guess.
 */
public final class Pricing {
    public record Price(double input, double output, double cacheRead, double cacheWrite) {
        static Price of(double in, double out, double cacheRead) {
            return new Price(in, out, cacheRead, in * 1.25);
        }
    }

    private static final Map<String, Price> TABLE = new HashMap<>();

    static {
        TABLE.put("claude-fable-5-2", Price.of(8, 40, 0.20));
        TABLE.put("claude-mythos-5-2", Price.of(8, 40, 0.20));
        TABLE.put("claude-fable-5-1", Price.of(10, 50, 0.25));
        TABLE.put("claude-mythos-5-1", Price.of(10, 50, 0.25));
        TABLE.put("claude-fable-5", Price.of(10, 50, 1.00));
        TABLE.put("claude-mythos-5", Price.of(10, 50, 1.00));
        TABLE.put("claude-opus-5-5", Price.of(4, 20, 0.20));
        TABLE.put("claude-opus-5", Price.of(5, 25, 0.50));
        TABLE.put("claude-opus-4-8", Price.of(5, 25, 0.50));
        TABLE.put("claude-opus-4-7", Price.of(5, 25, 0.50));
        TABLE.put("claude-opus-4-6", Price.of(5, 25, 0.50));
        TABLE.put("claude-sonnet-5-5", Price.of(2, 10, 0.10));
        TABLE.put("claude-sonnet-5", Price.of(2, 10, 0.20));
        TABLE.put("claude-sonnet-4-6", Price.of(3, 15, 0.30));
        TABLE.put("claude-haiku-5-5", Price.of(0.10, 0.50, 0.01));
        TABLE.put("claude-haiku-4-5", Price.of(1, 5, 0.10));
    }

    private Pricing() {}

    /** Merges user overrides from the store's pricing.json, if present. */
    public static void loadOverrides(Store store) {
        Path f = store.root().resolve("pricing.json");
        if (!Files.exists(f)) return;
        try {
            JsonNode root = Json.M.readTree(f.toFile());
            root.fields().forEachRemaining(en -> {
                JsonNode p = en.getValue();
                double in = p.path("input").asDouble();
                TABLE.put(en.getKey(), new Price(in, p.path("output").asDouble(),
                        p.path("cacheRead").asDouble(in * 0.1), p.path("cacheWrite").asDouble(in * 1.25)));
            });
        } catch (java.io.IOException e) {
            System.err.println("agentrr: ignoring unreadable pricing.json: " + e.getMessage());
        }
    }

    public static Price lookup(String model) {
        if (model == null) return null;
        String m = model.replaceAll("\\[.*]$", "").replaceAll("-\\d{8}$", "");
        if (m.startsWith("anthropic.")) m = m.substring("anthropic.".length());
        return TABLE.get(m);
    }

    public static Double cost(String model, long in, long out, long cacheRead, long cacheWrite) {
        Price p = lookup(model);
        if (p == null) return null;
        return (in * p.input + out * p.output + cacheRead * p.cacheRead + cacheWrite * p.cacheWrite) / 1_000_000.0;
    }
}
