package dev.agentrr.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a request into a stable match key so a replayed agent finds the recorded response
 * even when incidental details differ: JSON key order, the workspace's absolute path, dates,
 * UUIDs, temp paths and per-request metadata. Anything left over is a genuine divergence.
 */
public final class Normalizer {
    /** Top-level request fields that carry per-session identity rather than conversation content. */
    private static final Set<String> VOLATILE_FIELDS = Set.of("metadata", "user", "stream_options", "service_tier");

    private static final List<Rule> BUILTIN = List.of(
            new Rule(Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"), "<UUID>"),
            new Rule(Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(Z|[+-]\\d{2}:?\\d{2})?"), "<DATETIME>"),
            new Rule(Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}\\b"), "<DATE>"),
            new Rule(Pattern.compile("\\b\\d{1,2}:\\d{2}:\\d{2}\\b"), "<TIME>"),
            new Rule(Pattern.compile("(/private)?/var/folders/[^\\s\"'\\\\]+"), "<TMP>"),
            new Rule(Pattern.compile("(/private)?/tmp/[^\\s\"'\\\\]+"), "<TMP>"));

    public record Rule(Pattern pattern, String replacement) {}

    private final List<String> workspacePaths;
    private final List<Rule> extra;

    public Normalizer(Path workspace, List<String> extraPatterns) {
        this(List.of(workspace), extraPatterns);
    }

    /**
     * @param workspaces every directory that should normalize to {@code <WS>}. A replay passes both
     *                   its own workdir and the recording's, so paths echoed back verbatim from the
     *                   recorded responses don't count as divergence.
     */
    public Normalizer(List<Path> workspaces, List<String> extraPatterns) {
        Set<String> paths = new LinkedHashSet<>();
        for (Path w : workspaces) paths.addAll(pathVariants(w));
        List<String> sorted = new ArrayList<>(paths);
        sorted.sort(Comparator.comparingInt(String::length).reversed());
        this.workspacePaths = sorted;
        this.extra = new ArrayList<>();
        for (String p : extraPatterns) extra.add(new Rule(Pattern.compile(p), "<IGNORED>"));
    }

    /** Spellings of one directory: as given, symlink-resolved, and with/without macOS's /private prefix. */
    public static Set<String> pathVariants(Path dir) {
        Set<String> paths = new LinkedHashSet<>();
        Path abs = dir.toAbsolutePath().normalize();
        paths.add(abs.toString());
        try {
            paths.add(abs.toRealPath().toString());
        } catch (java.io.IOException ignored) {
            // directory may not exist (any more)
        }
        for (String p : List.copyOf(paths)) { // macOS: /var -> /private/var, /tmp -> /private/tmp
            if (p.startsWith("/private/")) paths.add(p.substring("/private".length()));
            else if (p.startsWith("/var/") || p.startsWith("/tmp/")) paths.add("/private" + p);
        }
        paths.remove("/");
        return paths;
    }

    /** Loads extra ignore regexes from .agentrr/normalize.txt (one per line, # comments). */
    public static List<String> loadExtraPatterns(Store store, List<String> cli) {
        List<String> out = new ArrayList<>(cli);
        Path f = store.root().resolve("normalize.txt");
        if (Files.exists(f)) {
            try {
                for (String line : Files.readAllLines(f)) {
                    String s = line.strip();
                    if (!s.isEmpty() && !s.startsWith("#")) out.add(s);
                }
            } catch (java.io.IOException ignored) {
                // optional file
            }
        }
        return out;
    }

    /** Canonical, normalized text of a request body (also used for human-readable diffs). */
    public String normalizeBody(byte[] body) {
        JsonNode node = Json.parse(body);
        String text;
        if (node != null && node.isObject()) {
            ObjectNode copy = ((ObjectNode) node).deepCopy();
            copy.remove(VOLATILE_FIELDS);
            text = Json.write(Json.canonical(copy));
        } else {
            text = new String(body, StandardCharsets.UTF_8);
        }
        return scrub(text);
    }

    public String scrub(String text) {
        for (String ws : workspacePaths) text = text.replace(ws, "<WS>");
        for (Rule r : BUILTIN) text = replaceAll(r, text);
        for (Rule r : extra) text = replaceAll(r, text);
        return text;
    }

    private static String replaceAll(Rule r, String text) {
        Matcher m = r.pattern.matcher(text);
        return m.find() ? m.replaceAll(Matcher.quoteReplacement(r.replacement)) : text;
    }

    public String matchKey(String method, String path, byte[] body) {
        String p = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        return Hash.sha256(method + " " + p + "\n" + normalizeBody(body));
    }
}
