package dev.agentrr.cli;

import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.report.HtmlReport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

public final class ViewCmd {
    static final String HELP = """
            Usage: agentrr view <run> [-o file.html] [--open]

            Writes a self-contained HTML report (no network, no external assets): token/cost
            chart per turn, expandable timeline with model output, tool calls and file diffs.
            """;

    private ViewCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("open", "help"), Set.of("o", "output"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        RunMeta meta = store.loadMeta(store.resolve(a.posOr(0, "last")));
        String out = a.opt("output", a.opt("o"));
        Path file = out != null ? Path.of(out) : store.root().resolve("reports").resolve(meta.id + ".html");
        try {
            if (file.toAbsolutePath().getParent() != null) Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, HtmlReport.render(store, meta));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.println("Report: " + file.toAbsolutePath());
        if (a.flag("open")) {
            String opener = System.getProperty("os.name").toLowerCase().contains("mac") ? "open" : "xdg-open";
            try {
                new ProcessBuilder(opener, file.toAbsolutePath().toString()).inheritIO().start();
            } catch (IOException e) {
                System.err.println("agentrr: couldn't open browser: " + e.getMessage());
            }
        }
        return 0;
    }
}
