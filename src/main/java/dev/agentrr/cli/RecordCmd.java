package dev.agentrr.cli;

import dev.agentrr.Main;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;
import dev.agentrr.proxy.Recorder;
import dev.agentrr.proxy.Upstreams;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RecordCmd {
    static final String HELP = """
            Usage: agentrr record [options] -- <agent command...>
                   agentrr record [options]          (proxy only; prints env to export)

            Starts a local proxy, points the agent at it via ANTHROPIC_BASE_URL / OPENAI_BASE_URL,
            and records every model request/response plus a workspace snapshot at each turn.

            Options:
              --name <label>               Name the run (usable as a run reference)
              --workspace <dir>            Directory to snapshot (default: cwd)
              --port <n>                   Proxy port (default: random)
              --anthropic-upstream <url>   Default: $ANTHROPIC_BASE_URL or https://api.anthropic.com
              --openai-upstream <url>      Default: $OPENAI_BASE_URL (sans /v1) or https://api.openai.com
              --ignore <regex>             Extra volatile text to normalize when matching (repeatable)
              --no-snapshot                Don't capture workspace state

            Examples:
              agentrr record --name fix-auth -- claude -p "fix the failing auth test"
              agentrr record -- aider --message "add input validation" src/api.py
            """;

    private RecordCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("no-snapshot", "help"),
                Set.of("port", "name", "workspace", "anthropic-upstream", "openai-upstream", "ignore"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        Path ws = Path.of(a.opt("workspace", ".")).toAbsolutePath().normalize();
        if (!Files.isDirectory(ws)) throw new dev.agentrr.core.CliException("workspace is not a directory: " + ws);

        String openaiEnv = System.getenv("OPENAI_BASE_URL");
        if (openaiEnv != null) openaiEnv = openaiEnv.replaceAll("/v1/?$", "");
        Upstreams up = new Upstreams(a.opt("anthropic-upstream", System.getenv("ANTHROPIC_BASE_URL")),
                a.opt("openai-upstream", openaiEnv));

        RunMeta meta = new RunMeta();
        meta.id = store.newRunId();
        meta.name = a.opt("name");
        meta.mode = "record";
        meta.createdAt = OffsetDateTime.now().toString();
        meta.command = a.rest.isEmpty() ? null : a.rest;
        meta.workspace = ws.toString();
        meta.upstreams = up.toMap();
        meta.version = Main.VERSION;

        Snapshotter snap = a.flag("no-snapshot") ? null : new Snapshotter(ws, store.objects);
        if (snap != null) meta.initialSnapshot = snap.snapshot();
        store.saveMeta(meta);

        Normalizer norm = new Normalizer(ws, Normalizer.loadExtraPatterns(store, a.opts("ignore")));
        Recorder rec = new Recorder(store, meta.id, snap, norm, up);
        int port = rec.start(a.intOpt("port", 0));
        Map<String, String> env = Upstreams.env(port);
        env.put("AGENTRR_RUN", meta.id);

        System.err.println(Ui.magenta("● agentrr") + " recording " + Ui.bold(meta.label())
                + Ui.dim(" · proxy 127.0.0.1:" + port + " → " + up.anthropic));

        AtomicBoolean finished = new AtomicBoolean();
        java.util.function.IntConsumer finish = code -> {
            if (!finished.compareAndSet(false, true)) return;
            rec.stop();
            meta.exitCode = code;
            meta.endedAt = OffsetDateTime.now().toString();
            if (snap != null) meta.finalSnapshot = snap.snapshot();
            store.saveMeta(meta);
            Summary.print(store, meta);
        };

        if (a.rest.isEmpty()) {
            System.err.println("Proxy mode. In another shell:");
            env.forEach((k, v) -> System.out.println("export " + k + "=" + v));
            System.err.println(Ui.dim("Ctrl-C to stop recording."));
            CountDownLatch forever = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> finish.accept(0)));
            try {
                forever.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 0;
        }
        return Child.run(a.rest, ws, env, finish);
    }
}
