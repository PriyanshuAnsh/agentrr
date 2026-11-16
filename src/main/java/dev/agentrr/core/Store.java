package dev.agentrr.core;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * On-disk layout:
 * <pre>
 * .agentrr/
 *   objects/ab/cdef...      gzip blobs (request/response bodies, file contents, trees)
 *   runs/&lt;id&gt;/run.json      run metadata
 *   runs/&lt;id&gt;/events.jsonl  one Event per line
 * </pre>
 */
public final class Store {
    public static final String DIR = ".agentrr";
    private static final DateTimeFormatter ID_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final SecureRandom RNG = new SecureRandom();

    private final Path root;
    public final ObjectStore objects;

    public Store(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.objects = new ObjectStore(this.root.resolve("objects"));
    }

    /** Uses $AGENTRR_HOME if set, otherwise the nearest .agentrr walking up from cwd, otherwise ./.agentrr. */
    public static Store locate() {
        String env = System.getProperty("agentrr.home", System.getenv("AGENTRR_HOME"));
        if (env != null && !env.isBlank()) return new Store(Path.of(env));
        Path cwd = Path.of("").toAbsolutePath();
        for (Path p = cwd; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve(DIR))) return new Store(p.resolve(DIR));
        }
        return new Store(cwd.resolve(DIR));
    }

    public Path root() {
        return root;
    }

    public String newRunId() {
        byte[] b = new byte[2];
        RNG.nextBytes(b);
        return LocalDateTime.now().format(ID_FMT) + "-" + HexFormat.of().formatHex(b);
    }

    public Path runDir(String id) {
        return root.resolve("runs").resolve(id);
    }

    public void saveMeta(RunMeta meta) {
        try {
            Path dir = runDir(meta.id);
            Files.createDirectories(dir);
            Path tmp = dir.resolve("run.json.tmp");
            Files.writeString(tmp, Json.pretty(meta));
            Files.move(tmp, dir.resolve("run.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public RunMeta loadMeta(String id) {
        try {
            return Json.M.readValue(runDir(id).resolve("run.json").toFile(), RunMeta.class);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read run " + id, e);
        }
    }

    /** All runs, oldest first. */
    public List<RunMeta> listRuns() {
        Path runs = root.resolve("runs");
        if (!Files.isDirectory(runs)) return List.of();
        try (Stream<Path> s = Files.list(runs)) {
            List<RunMeta> out = new ArrayList<>();
            for (Path p : s.filter(p -> Files.exists(p.resolve("run.json"))).toList()) {
                out.add(loadMeta(p.getFileName().toString()));
            }
            out.sort(Comparator.comparing((RunMeta m) -> m.createdAt == null ? "" : m.createdAt).thenComparing(m -> m.id));
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Resolves a user-supplied run reference: "last", "last~N", a run name, a full id or a unique id prefix.
     */
    public String resolve(String ref) {
        List<RunMeta> runs = listRuns();
        if (runs.isEmpty()) throw new CliException("no runs recorded yet (store: " + root + ")");
        if (ref == null || ref.equals("last")) return runs.getLast().id;
        if (ref.startsWith("last~")) {
            int n = Integer.parseInt(ref.substring(5));
            if (n >= runs.size()) throw new CliException("only " + runs.size() + " runs recorded");
            return runs.get(runs.size() - 1 - n).id;
        }
        List<RunMeta> byName = runs.stream().filter(r -> ref.equals(r.name)).toList();
        if (!byName.isEmpty()) return byName.getLast().id;
        List<RunMeta> matches = runs.stream().filter(r -> r.id.startsWith(ref)).toList();
        if (matches.size() == 1) return matches.getFirst().id;
        if (matches.isEmpty()) throw new CliException("no run matches '" + ref + "'");
        throw new CliException("'" + ref + "' is ambiguous (" + matches.size() + " runs match)");
    }

    public synchronized void appendEvent(String runId, Event e) {
        try {
            Path f = runDir(runId).resolve("events.jsonl");
            Files.createDirectories(f.getParent());
            try (BufferedWriter w = Files.newBufferedWriter(f, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                w.write(Json.write(e));
                w.write('\n');
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /** Events sorted by seq (they are appended in completion order, which can differ under concurrency). */
    public List<Event> loadEvents(String runId) {
        Path f = runDir(runId).resolve("events.jsonl");
        if (!Files.exists(f)) return List.of();
        try {
            List<Event> out = new ArrayList<>();
            for (String line : Files.readAllLines(f)) {
                if (line.isBlank()) continue;
                out.add(Json.M.readValue(line, Event.class));
            }
            out.sort(Comparator.comparingInt(e -> e.seq));
            return out;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public List<Event> loadLlmEvents(String runId) {
        return loadEvents(runId).stream().filter(Event::isLlm).toList();
    }
}
