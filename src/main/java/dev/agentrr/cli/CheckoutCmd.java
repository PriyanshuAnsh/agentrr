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
import java.util.List;
import java.util.Set;

public final class CheckoutCmd {
    static final String HELP = """
            Usage: agentrr checkout <run> <dir> [--turn N | --final]

            Writes the workspace as it was right before turn N (default: the run's starting state;
            --final: the end state) into <dir>, which must be empty or not exist.
            """;

    private CheckoutCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("final", "help"), Set.of("turn"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        RunMeta meta = store.loadMeta(store.resolve(a.pos(0, "run")));
        Path dir = Path.of(a.pos(1, "dir")).toAbsolutePath().normalize();
        String tree;
        String what;
        if (a.flag("final")) {
            tree = meta.finalSnapshot;
            what = "final state";
        } else if (a.opt("turn") != null) {
            List<Timeline.Step> steps = Timeline.build(store, meta, store.loadEvents(meta.id));
            int n = a.intOpt("turn", 1);
            if (n < 1 || n > steps.size() + 1) throw new CliException("--turn must be 1.." + (steps.size() + 1));
            tree = n == steps.size() + 1 ? meta.finalSnapshot : steps.get(n - 1).before();
            what = "state before turn #" + n;
        } else {
            tree = meta.initialSnapshot;
            what = "initial state";
        }
        if (tree == null) throw new CliException("run " + meta.id + " has no snapshot for that point (recorded with --no-snapshot?)");
        try {
            if (Files.exists(dir)) {
                try (var s = Files.list(dir)) {
                    if (s.findAny().isPresent()) throw new CliException("target directory is not empty: " + dir);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Tree t = Tree.load(store.objects, tree);
        Snapshotter.materialize(store.objects, t, dir, null);
        System.out.println("Checked out " + what + " of " + meta.label() + " → " + dir + " (" + t.files.size() + " files)");
        if (!t.skipped.isEmpty()) System.out.println(Ui.yellow("  note: " + t.skipped.size() + " oversized file(s) were not captured"));
        return 0;
    }
}
