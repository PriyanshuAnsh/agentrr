package dev.agentrr.cli;

import dev.agentrr.Main;
import dev.agentrr.core.CliException;
import dev.agentrr.core.Event;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.PathRewrite;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;
import dev.agentrr.core.Tree;
import dev.agentrr.proxy.ReplayServer;
import dev.agentrr.proxy.Upstreams;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ReplayCmd {
    static final String HELP = """
            Usage: agentrr replay <run> [options] [-- <command...>]

            Restores the run's starting workspace into a fresh directory and re-runs the agent
            against the recorded model responses. No API key, no cost, same outputs. Tools the
            agent calls still execute for real, so the replay proves (or disproves) that the run
            is reproducible. The replay is recorded as a new run: diff it against the original.
            Absolute paths into the recorded workspace inside tool calls are rewritten to the
            replay workdir, so a replay never touches the original project.

            Options:
              --workdir <dir>        Where to restore the workspace (default: new temp dir)
              --in-place             Use the current directory as-is instead of restoring
              --strict               Exact matches only (no fuzzy endpoint+model+depth fallback)
              --on-miss <mode>       error (default): fail the request | live: forward upstream
              --realtime             Reproduce original streaming timing (same as --speed 1)
              --speed <x>            Timing multiplier, e.g. 4 = 4x faster (default: instant)
              --serve                Only start the replay proxy; print env and wait
              --port <n>             Proxy port (default: random)
              --name <label>         Name for the replay run
              --ignore <regex>       Extra volatile text to normalize (repeatable)
            """;

    private ReplayCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("strict", "realtime", "in-place", "serve", "help"),
                Set.of("workdir", "on-miss", "speed", "port", "name", "ignore"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        RunMeta src = store.loadMeta(store.resolve(a.pos(0, "run")));
        List<Event> events = store.loadEvents(src.id);
        if (events.isEmpty()) throw new CliException("run " + src.id + " has no recorded requests");

        ReplayServer.OnMiss onMiss = switch (a.opt("on-miss", "error")) {
            case "error" -> ReplayServer.OnMiss.ERROR;
            case "live" -> ReplayServer.OnMiss.LIVE;
            default -> throw new CliException("--on-miss must be 'error' or 'live'");
        };
        double speed = a.flag("realtime") ? 1.0 : a.doubleOpt("speed", 0);

        Path ws;
        if (a.flag("in-place")) {
            ws = Path.of("").toAbsolutePath();
        } else {
            ws = prepareWorkdir(a.opt("workdir"));
            if (src.initialSnapshot != null) {
                Snapshotter.materialize(store.objects, Tree.load(store.objects, src.initialSnapshot), ws, null);
            }
        }

        List<String> cmd = a.rest.isEmpty() ? src.command : a.rest;
        boolean serveOnly = a.flag("serve") || cmd == null || cmd.isEmpty();

        RunMeta meta = new RunMeta();
        meta.id = store.newRunId();
        meta.name = a.opt("name");
        meta.mode = "replay";
        meta.sourceRun = src.id;
        meta.createdAt = OffsetDateTime.now().toString();
        meta.command = serveOnly ? null : cmd;
        meta.workspace = ws.toString();
        meta.upstreams = src.upstreams;
        meta.version = Main.VERSION;
        Snapshotter snap = new Snapshotter(ws, store.objects);
        meta.initialSnapshot = snap.snapshot();
        store.saveMeta(meta);

        List<Path> wsPaths = src.workspace == null ? List.of(ws) : List.of(ws, Path.of(src.workspace));
        Normalizer norm = new Normalizer(wsPaths, Normalizer.loadExtraPatterns(store, a.opts("ignore")));
        ReplayServer server = new ReplayServer(store, meta.id, snap, norm, Upstreams.from(src.upstreams),
                events, a.flag("strict"), onMiss, speed, PathRewrite.of(src.workspace, ws));
        int port = server.start(a.intOpt("port", 0));
        Map<String, String> env = Upstreams.env(port);
        env.put("AGENTRR_RUN", meta.id);
        env.put("AGENTRR_REPLAY_OF", src.id);
        if (onMiss == ReplayServer.OnMiss.ERROR) {
            // Agents refuse to start without a key; the replay never sends it anywhere.
            env.putIfAbsent("ANTHROPIC_API_KEY", System.getenv().getOrDefault("ANTHROPIC_API_KEY", "agentrr-replay"));
            env.putIfAbsent("OPENAI_API_KEY", System.getenv().getOrDefault("OPENAI_API_KEY", "agentrr-replay"));
        }

        System.err.println(Ui.magenta("● agentrr") + " replaying " + Ui.bold(src.label()) + " as " + Ui.bold(meta.id)
                + Ui.dim(" · proxy 127.0.0.1:" + port + " · workdir " + ws));

        AtomicBoolean finished = new AtomicBoolean();
        java.util.function.IntConsumer finish = code -> {
            if (!finished.compareAndSet(false, true)) return;
            server.stop();
            meta.exitCode = code;
            meta.endedAt = OffsetDateTime.now().toString();
            meta.finalSnapshot = snap.snapshot();
            meta.replayStats = server.stats();
            store.saveMeta(meta);
            Summary.print(store, meta);
            report(store, src, meta, server);
        };

        if (serveOnly) {
            System.err.println("Replay proxy ready. Run your agent with:");
            env.forEach((k, v) -> System.out.println("export " + k + "=" + v));
            Runtime.getRuntime().addShutdownHook(new Thread(() -> finish.accept(0)));
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 0;
        }
        int code = Child.run(cmd, ws, env, finish);
        return server.misses().isEmpty() ? code : (code == 0 ? 3 : code);
    }

    private static void report(Store store, RunMeta src, RunMeta replay, ReplayServer server) {
        Map<String, Integer> s = server.stats();
        System.err.printf("  replay: %s exact · %s fuzzy · %s live · %s miss%n",
                Ui.green(String.valueOf(s.get("exact"))), Ui.yellow(String.valueOf(s.get("fuzzy"))),
                Ui.blue(String.valueOf(s.get("live"))), s.get("miss") > 0 ? Ui.red(String.valueOf(s.get("miss"))) : "0");
        for (ReplayServer.Miss m : server.misses()) {
            System.err.println("  " + Ui.red("✘ miss #" + m.seq()) + " " + m.reason());
        }
        int left = server.unconsumedLlm();
        if (left > 0) System.err.println("  " + Ui.yellow("! " + left + " recorded model turns were never requested"));
        if (src.finalSnapshot != null && replay.finalSnapshot != null) {
            List<Tree.Change> d = Tree.diff(Tree.load(store.objects, src.finalSnapshot), Tree.load(store.objects, replay.finalSnapshot));
            if (d.isEmpty()) {
                System.err.println("  " + Ui.green("✔ deterministic: final workspace is byte-identical to the recording"));
            } else {
                System.err.println("  " + Ui.red("✘ final workspace differs from the recording in " + d.size() + " file(s)")
                        + Ui.dim(" → agentrr diff " + src.id + " " + replay.id));
            }
        }
    }

    private static Path prepareWorkdir(String dir) {
        try {
            if (dir == null) return Files.createTempDirectory("agentrr-replay-").toRealPath();
            Path p = Path.of(dir).toAbsolutePath().normalize();
            if (Files.exists(p)) {
                try (var s = Files.list(p)) {
                    if (s.findAny().isPresent()) throw new CliException("--workdir must be empty or not exist: " + p);
                }
            }
            Files.createDirectories(p);
            return p;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
