package dev.agentrr.proxy;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Path-prefix routing. The agent is pointed at the proxy via base-URL env vars, so no TLS
 * interception is needed:
 * <ul>
 *   <li>{@code ANTHROPIC_BASE_URL=http://127.0.0.1:PORT} -> /v1/... -> Anthropic</li>
 *   <li>{@code OPENAI_BASE_URL=http://127.0.0.1:PORT/openai/v1} -> /openai/v1/... -> OpenAI</li>
 * </ul>
 */
public final class Upstreams {
    public static final String OPENAI_PREFIX = "/openai";

    public final String anthropic;
    public final String openai;

    public record Route(String provider, String url) {}

    public Upstreams(String anthropic, String openai) {
        this.anthropic = strip(anthropic == null ? "https://api.anthropic.com" : anthropic);
        this.openai = strip(openai == null ? "https://api.openai.com" : openai);
    }

    public static Upstreams from(Map<String, String> m) {
        return new Upstreams(m.get("anthropic"), m.get("openai"));
    }

    public Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("anthropic", anthropic);
        m.put("openai", openai);
        return m;
    }

    public Route route(String pathAndQuery) {
        if (pathAndQuery.startsWith(OPENAI_PREFIX + "/")) {
            return new Route("openai", openai + pathAndQuery.substring(OPENAI_PREFIX.length()));
        }
        return new Route("anthropic", anthropic + pathAndQuery);
    }

    public static String provider(String path) {
        return path.startsWith(OPENAI_PREFIX + "/") ? "openai" : "anthropic";
    }

    /** Model-turn endpoints; everything else is "aux". */
    public static boolean isLlmPath(String pathAndQuery) {
        String p = pathAndQuery.contains("?") ? pathAndQuery.substring(0, pathAndQuery.indexOf('?')) : pathAndQuery;
        return p.endsWith("/v1/messages") || p.endsWith("/chat/completions") || p.endsWith("/v1/responses");
    }

    public static Map<String, String> env(int port) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ANTHROPIC_BASE_URL", "http://127.0.0.1:" + port);
        env.put("OPENAI_BASE_URL", "http://127.0.0.1:" + port + OPENAI_PREFIX + "/v1");
        return env;
    }

    private static String strip(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
