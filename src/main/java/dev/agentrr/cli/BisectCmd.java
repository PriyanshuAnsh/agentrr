package dev.agentrr.cli;

import dev.agentrr.core.CliException;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * git-bisect over an agent run's workspace states. Each model turn that changed files yields
 * a state; we binary-search for the first state where the check command fails. No model calls
 * are made: states are materialized from snapshots, so a 200-turn run needs ~8 checks.
 */
public final class BisectCmd {
    static final String HELP = """
            Usage: agentrr bisect <run> --check "<shell command>" [options]

            Finds the first model turn after which the check fails (exit != 0). Exit 125 = skip
            this state (like git bisect). Each state is materialized in a scratch directory.

            Options:
              --check <cmd>      Run via 'sh -c' inside the materialized workspace (required)
              --good <turn>      Known-good point: state after this turn (0 = start). By default the
                                 start is tried, then later states until the check first passes
                                 (handles tests the agent itself wrote mid-run)
              --link <path>      Symlink <path> from the original workspace into the scratch dir,
                                 e.g. --link node_modules (repeatable; for deps not in snapshots)
              --timeout <sec>    Per-check timeout, counts as failure (default 300)
              --verbose          Stream check output
              --keep             Keep the scratch directory
            """;

    record State(int afterTurn, String tree) {}

    enum Result { PASS, FAIL, SKIP }

    private BisectCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("verbose", "keep", "help"), Set.of("check", "link", "timeout", "good"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        String check = a.opt("check");
        if (check == null) throw new CliException("--check \"<command>\" is required (see agentrr bisect --help)");
        Store store = Store.locate();
        RunMeta meta = store.loadMeta(store.resolve(a.posOr(0, "last")));
        List<Timeline.Step> steps = Timeline.build(store, meta, store.loadEvents(meta.id));
        if (meta.initialSnapshot == null || meta.finalSnapshot == null) {
            throw new CliException("run " + meta.id + " has no workspace snapshots");
        }

        List<State> states = new ArrayList<>();
        states.add(new State(0, meta.initialSnapshot));
        for (Timeline.Step s : steps) {
            if (s.after() != null && !s.after().equals(states.getLast().tree())) states.add(new State(s.n(), s.after()));
        }
        if (!meta.finalSnapshot.equals(states.getLast().tree())) states.add(new State(steps.size(), meta.finalSnapshot));
        System.out.println(Ui.bold("Bisecting " + meta.label()) + Ui.dim(" · " + steps.size() + " turns → "
                + (states.size() - 1) + " that changed files · check: " + check));

        Path scratch;
        try {
            scratch = Files.createTempDirectory("agentrr-bisect-").toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Checker checker = new Checker(store, scratch, Path.of(meta.workspace), a.opts("link"), check,
                a.intOpt("timeout", 300), a.flag("verbose"));
        try {
            int lo = findGood(states, checker, a.opt("good") == null ? -1 : a.intOpt("good", 0));
            if (lo < 0) {
                System.out.println(Ui.yellow("The check never passes in this run — nothing to bisect."));
                checker.printTail();
                return 2;
            }
            Result last = checker.test(states.getLast(), "end of run");
            if (last == Result.PASS) {
                System.out.println(Ui.green("Check passes at the end of the run — this run didn't break it."));
                return 0;
            }
            if (last == Result.SKIP) throw new CliException("check skipped (exit 125) on the final state; can't bisect");

            int hi = states.size() - 1;
            Set<Integer> skipped = new HashSet<>();
            while (true) {
                List<Integer> candidates = new ArrayList<>();
                for (int i = lo + 1; i < hi; i++) if (!skipped.contains(i)) candidates.add(i);
                if (candidates.isEmpty()) break;
                int mid = (lo + hi) / 2;
                int pick = candidates.stream().min(Comparator.comparingInt(i -> Math.abs(i - mid))).orElseThrow();
                State s = states.get(pick);
                Result r = checker.test(s, "after turn #" + s.afterTurn());
                if (r == Result.PASS) lo = pick;
                else if (r == Result.FAIL) hi = pick;
                else skipped.add(pick);
            }

            System.out.println();
            State bad = states.get(hi), good = states.get(lo);
            boolean ambiguous = hi - lo > 1;
            if (ambiguous) {
                System.out.println(Ui.yellow("Culprit is one of turns #" + (good.afterTurn() + 1) + "–#" + bad.afterTurn()
                        + " (states in between were skipped)."));
            } else {
                System.out.println(Ui.red(Ui.bold("✘ First bad turn: #" + bad.afterTurn())) + Ui.dim("  ("
                        + checker.count + " checks, last good state: " + (good.afterTurn() == 0 ? "start" : "after #" + good.afterTurn()) + ")"));
            }
            for (int t = good.afterTurn() + 1; t <= bad.afterTurn(); t++) {
                Timeline.Step s = steps.get(t - 1);
                if (!s.changes().isEmpty() || t == bad.afterTurn()) System.out.println(ShowCmd.line(store, s));
            }
            List<Tree.Change> introduced = Tree.diff(Tree.load(store.objects, good.tree()), Tree.load(store.objects, bad.tree()));
            System.out.println();
            System.out.println(Ui.bold("Change that broke the check:"));
            for (Tree.Change c : introduced) {
                System.out.println(Ui.bold("  " + c.type() + " " + c.path()));
                System.out.println(Ui.indent(Ui.colorDiff(Ui.truncate(Timeline.fileDiff(store.objects, c).stripTrailing(), 40)), "    "));
            }
            System.out.println();
            System.out.println(Ui.bold("Check output at the bad state:"));
            checker.test(bad, null);
            checker.printTail();
            System.out.println(Ui.dim("\nNext: agentrr show " + meta.id + " --turn " + bad.afterTurn()
                    + "   (what the model saw and why it made this change)"));
            return 1;
        } finally {
            if (!a.flag("keep")) deleteTree(scratch);
            else System.out.println(Ui.dim("scratch dir kept: " + scratch));
        }
    }

    /** Index of a passing state to bisect from, or -1. */
    static int findGood(List<State> states, Checker checker, int goodTurn) {
        if (goodTurn >= 0) {
            int idx = 0;
            for (int i = 0; i < states.size(); i++) if (states.get(i).afterTurn() <= goodTurn) idx = i;
            Result r = checker.test(states.get(idx), label(states.get(idx)));
            if (r != Result.PASS) throw new CliException("--good " + goodTurn + " state does not pass the check");
            return idx;
        }
        for (int i = 0; i < states.size() - 1; i++) {
            Result r = checker.test(states.get(i), label(states.get(i)));
            if (r == Result.PASS) {
                if (i > 0) System.out.println(Ui.dim("  (check first passes " + label(states.get(i)) + "; bisecting from there)"));
                return i;
            }
        }
        return -1;
    }

    static String label(State s) {
        return s.afterTurn() == 0 ? "start of run" : "after turn #" + s.afterTurn();
    }

    static final class Checker {
        final Store store;
        final Path dir;
        final Path origin;
        final List<String> links;
        final String cmd;
        final int timeoutSec;
        final boolean verbose;
        Tree current;
        int count;
        Path log;

        Checker(Store store, Path dir, Path origin, List<String> links, String cmd, int timeoutSec, boolean verbose) {
            this.store = store;
            this.dir = dir;
            this.origin = origin;
            this.links = links;
            this.cmd = cmd;
            this.timeoutSec = timeoutSec;
            this.verbose = verbose;
        }

        Result test(State s, String label) {
            Tree target = Tree.load(store.objects, s.tree());
            Snapshotter.materialize(store.objects, target, dir, current);
            current = target;
            linkDeps();
            long t0 = System.nanoTime();
            int code;
            try {
                log = Files.createTempFile("agentrr-bisect-", ".log");
                ProcessBuilder pb = new ProcessBuilder("sh", "-c", cmd).directory(dir.toFile()).redirectErrorStream(true);
                if (verbose && label != null) pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);
                else pb.redirectOutput(log.toFile());
                pb.environment().put("AGENTRR_BISECT_TURN", String.valueOf(s.afterTurn()));
                Process p = pb.start();
                if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    code = -1;
                } else {
                    code = p.exitValue();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CliException("interrupted");
            }
            Result r = code == 0 ? Result.PASS : code == 125 ? Result.SKIP : Result.FAIL;
            if (label != null) {
                count++;
                String res = switch (r) {
                    case PASS -> Ui.green("pass");
                    case FAIL -> Ui.red(code == -1 ? "fail (timeout)" : "fail (exit " + code + ")");
                    case SKIP -> Ui.yellow("skip");
                };
                System.out.println("  " + Ui.dim("check " + Ui.pad(label, 16)) + " " + res
                        + Ui.dim("  " + Ui.duration((System.nanoTime() - t0) / 1_000_000)));
            }
            return r;
        }

        void linkDeps() {
            for (String l : links) {
                Path src = origin.resolve(l).normalize();
                Path dst = dir.resolve(l).normalize();
                if (!dst.startsWith(dir) || Files.exists(dst, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !Files.exists(src)) continue;
                try {
                    Files.createDirectories(dst.getParent());
                    Files.createSymbolicLink(dst, src);
                } catch (IOException e) {
                    System.err.println("agentrr: cannot link " + l + ": " + e.getMessage());
                }
            }
        }

        void printTail() {
            if (log == null || !Files.exists(log)) return;
            try {
                List<String> lines = Files.readAllLines(log);
                int from = Math.max(0, lines.size() - 20);
                for (String l : lines.subList(from, lines.size())) System.out.println(Ui.dim("  │ ") + l);
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    static void deleteTree(Path p) {
        try (var walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException ignored) {
                    // best effort cleanup
                }
            });
        } catch (IOException ignored) {
            // best effort cleanup
        }
    }
}
