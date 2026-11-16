package dev.agentrr.cli;

import dev.agentrr.core.Event;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;

import java.util.List;

/** End-of-run summary shared by record and replay. */
final class Summary {
    private Summary() {}

    static void print(Store store, RunMeta meta) {
        List<Event> events = store.loadEvents(meta.id);
        List<Timeline.Step> steps = Timeline.build(store, meta, events);
        Timeline.Totals t = Timeline.totals(steps, events);
        int changed = 0;
        if (meta.initialSnapshot != null && meta.finalSnapshot != null) {
            changed = Tree.diff(Tree.load(store.objects, meta.initialSnapshot), Tree.load(store.objects, meta.finalSnapshot)).size();
        }
        System.err.println();
        System.err.println(Ui.bold("● " + meta.mode + " " + meta.label()) + Ui.dim("  exit " + meta.exitCode));
        String cost = "est. " + Ui.cost(t.cost());
        if ("replay".equals(meta.mode)) {
            double live = 0;
            for (Timeline.Step s : steps) {
                if ("live".equals(s.event().replay) && s.turn().cost() != null) live += s.turn().cost();
            }
            cost = "recorded " + Ui.cost(t.cost()) + ", spent " + Ui.cost(live);
        }
        System.err.printf("  %d model turns, %d aux calls · in %s (cached %s) · out %s · %s · %s%n",
                steps.size(), events.size() - steps.size(), Ui.tokens(t.input() + t.cacheRead() + t.cacheWrite()),
                Ui.tokens(t.cacheRead()), Ui.tokens(t.output()), cost, Ui.duration(t.wallMs()));
        System.err.printf("  %d files changed · inspect: %s%n", changed,
                Ui.cyan("agentrr show " + meta.id) + Ui.dim(" | ") + Ui.cyan("agentrr view " + meta.id + " --open"));
    }
}
