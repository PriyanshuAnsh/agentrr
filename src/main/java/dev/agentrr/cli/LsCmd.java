package dev.agentrr.cli;

import dev.agentrr.core.Event;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;

import java.util.List;
import java.util.Set;

public final class LsCmd {
    private LsCmd() {}

    public static int run(String[] argv) {
        Args.parse(argv, 1, Set.of("help"), Set.of());
        Store store = Store.locate();
        List<RunMeta> runs = store.listRuns();
        if (runs.isEmpty()) {
            System.out.println("No runs yet. Try: agentrr record -- <your agent command>");
            return 0;
        }
        System.out.println(Ui.dim(Ui.pad("RUN", 22) + Ui.pad("NAME", 14) + Ui.pad("MODE", 16) + Ui.padLeft("TURNS", 6)
                + Ui.padLeft("TOKENS", 9) + Ui.padLeft("COST", 9) + "  EXIT  COMMAND"));
        for (RunMeta m : runs) {
            List<Event> events = store.loadEvents(m.id);
            List<Timeline.Step> steps = Timeline.build(store, m, events);
            Timeline.Totals t = Timeline.totals(steps, events);
            String mode = m.mode;
            if ("replay".equals(m.mode) && m.sourceRun != null) mode = "replay←" + m.sourceRun.substring(m.sourceRun.length() - 4);
            String exit = m.exitCode == null ? "…" : (m.exitCode == 0 ? Ui.green("0") : Ui.red(String.valueOf(m.exitCode)));
            String cmd = m.command == null ? Ui.dim("(proxy)") : String.join(" ", m.command);
            if (cmd.length() > 50) cmd = cmd.substring(0, 47) + "...";
            System.out.println(Ui.pad(Ui.cyan(m.id), 22) + Ui.pad(m.name == null ? "" : m.name, 14) + Ui.pad(mode, 16)
                    + Ui.padLeft(String.valueOf(steps.size()), 6)
                    + Ui.padLeft(Ui.tokens(t.input() + t.cacheRead() + t.cacheWrite() + t.output()), 9)
                    + Ui.padLeft(Ui.cost(t.cost()), 9) + "  " + Ui.pad(exit, 4) + "  " + cmd);
        }
        return 0;
    }
}
