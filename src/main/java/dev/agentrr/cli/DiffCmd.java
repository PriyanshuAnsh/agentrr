package dev.agentrr.cli;

import dev.agentrr.core.Event;
import dev.agentrr.core.Json;
import dev.agentrr.core.JsonDiff;
import dev.agentrr.core.LineDiff;
import dev.agentrr.core.Normalizer;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;
import dev.agentrr.core.Turn;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class DiffCmd {
    static final String HELP = """
            Usage: agentrr diff <runA> <runB> [--full] [--no-files]

            Aligns two runs turn by turn and pinpoints the first divergence:
              • same request, different response  → the model answered differently (sampling, model/version change)
              • different request                  → something the agent sent changed (tool output, prompt, config)
            Then diffs the final workspaces.
            """;

    private DiffCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("full", "no-files", "help"), Set.of());
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        RunMeta ma = store.loadMeta(store.resolve(a.pos(0, "runA")));
        RunMeta mb = store.loadMeta(store.resolve(a.pos(1, "runB")));
        List<Event> ea = store.loadEvents(ma.id), eb = store.loadEvents(mb.id);
        List<Timeline.Step> sa = Timeline.build(store, ma, ea), sb = Timeline.build(store, mb, eb);
        boolean full = a.flag("full");
        int maxLines = full ? Integer.MAX_VALUE : 30;

        List<String> extra = new ArrayList<>();
        if (mb.workspace != null) extra.add(Pattern.quote(mb.workspace));
        Normalizer norm = new Normalizer(Path.of(ma.workspace == null ? "." : ma.workspace),
                Normalizer.loadExtraPatterns(store, extra));

        Timeline.Totals ta = Timeline.totals(sa, ea), tb = Timeline.totals(sb, eb);
        System.out.println(Ui.bold("A ") + Ui.cyan(ma.label()) + Ui.dim(String.format("  %d turns · %s tokens · %s · exit %s",
                sa.size(), Ui.tokens(ta.input() + ta.cacheRead() + ta.cacheWrite() + ta.output()), Ui.cost(ta.cost()), ma.exitCode)));
        System.out.println(Ui.bold("B ") + Ui.cyan(mb.label()) + Ui.dim(String.format("  %d turns · %s tokens · %s · exit %s",
                sb.size(), Ui.tokens(tb.input() + tb.cacheRead() + tb.cacheWrite() + tb.output()), Ui.cost(tb.cost()), mb.exitCode)));
        System.out.println();

        int n = Math.max(sa.size(), sb.size());
        int divergedAt = -1;
        for (int i = 0; i < n; i++) {
            Timeline.Step x = i < sa.size() ? sa.get(i) : null;
            Timeline.Step y = i < sb.size() ? sb.get(i) : null;
            String mark;
            if (x == null || y == null) {
                mark = Ui.red("only in " + (x == null ? "B" : "A"));
            } else {
                boolean reqSame = sameRequest(store, norm, x.event(), y.event());
                boolean respSame = sameResponse(x.turn(), y.turn());
                mark = reqSame && respSame ? Ui.green("=") : !reqSame ? Ui.red("≠ request") : Ui.yellow("≠ response");
                if (divergedAt < 0 && !(reqSame && respSame)) divergedAt = i;
            }
            if (divergedAt < 0 && x != null && y != null) {
                System.out.println(Ui.padLeft("#" + (i + 1), 4) + "  " + mark + "  " + Ui.dim(x.turn().actionSummary()));
            } else {
                System.out.println(Ui.padLeft("#" + (i + 1), 4) + "  " + Ui.pad(mark, 12)
                        + " A: " + (x == null ? Ui.dim("—") : x.turn().actionSummary()));
                System.out.println("                   B: " + (y == null ? Ui.dim("—") : y.turn().actionSummary()));
            }
            if (divergedAt < 0 && (x == null || y == null)) divergedAt = i;
        }
        System.out.println();

        if (divergedAt < 0) {
            System.out.println(Ui.green("✔ runs are equivalent: " + n + " turns with identical requests and responses"));
        } else {
            explain(store, norm, sa, sb, divergedAt, maxLines);
        }

        if (!a.flag("no-files") && ma.finalSnapshot != null && mb.finalSnapshot != null) {
            List<Tree.Change> changes = Tree.diff(Tree.load(store.objects, ma.finalSnapshot), Tree.load(store.objects, mb.finalSnapshot));
            System.out.println();
            if (changes.isEmpty()) {
                System.out.println(Ui.green("✔ final workspaces are identical"));
            } else {
                System.out.println(Ui.bold("Final workspace A → B: " + changes.size() + " file(s) differ"));
                for (Tree.Change c : changes) {
                    System.out.println(Ui.bold("  " + c.type() + " " + c.path()) + Ui.dim(" " + Timeline.changeStat(store.objects, c)));
                    System.out.println(Ui.indent(Ui.colorDiff(Ui.truncate(Timeline.fileDiff(store.objects, c).stripTrailing(), maxLines)), "    "));
                }
            }
        }
        return divergedAt < 0 ? 0 : 1;
    }

    private static void explain(Store store, Normalizer norm, List<Timeline.Step> sa, List<Timeline.Step> sb, int i, int maxLines) {
        System.out.println(Ui.bold("First divergence at turn #" + (i + 1)));
        if (i >= sa.size() || i >= sb.size()) {
            System.out.println("  Run " + (i >= sa.size() ? "A" : "B") + " stopped after " + i + " turns; the other kept going.");
            if (i > 0) {
                Turn x = sa.get(i - 1).turn(), y = sb.get(i - 1).turn();
                System.out.println("  Last shared turn stop reasons: A=" + x.stopReason + ", B=" + y.stopReason);
            }
            return;
        }
        Timeline.Step x = sa.get(i), y = sb.get(i);
        if (sameRequest(store, norm, x.event(), y.event())) {
            System.out.println("  Identical request, " + Ui.yellow("different model output")
                    + " → sampling nondeterminism or a different model/version served it.");
            if (x.turn().model != null && !x.turn().model.equals(y.turn().model)) {
                System.out.println("  Model: A=" + x.turn().model + "  B=" + y.turn().model);
            }
            String d = LineDiff.unified(render(x.turn()), render(y.turn()), 3);
            System.out.println(Ui.indent(Ui.colorDiff(Ui.truncate(d.stripTrailing(), maxLines)), "    "));
            return;
        }
        JsonDiff.Difference d = JsonDiff.firstInRequests(norm,
                store.objects.get(x.event().reqBody), store.objects.get(y.event().reqBody));
        System.out.println("  The agent " + Ui.red("sent a different request") + (d == null ? "" : " — first difference at"));
        if (d != null) {
            System.out.println("    " + Ui.bold(d.path()));
            System.out.println("    A: " + d.left());
            System.out.println("    B: " + d.right());
        }
        if (i > 0 && sameResponse(sa.get(i - 1).turn(), sb.get(i - 1).turn())) {
            System.out.println(Ui.dim("  Turn #" + i + " responses were identical, so the difference came from the environment:"));
            System.out.println(Ui.dim("  tool results (command output, file contents, timestamps) or the agent's own prompt/config."));
        } else if (i == 0) {
            System.out.println(Ui.dim("  Divergence at the very first request: different prompt, system prompt, tools or model settings."));
        }
    }

    static boolean sameRequest(Store store, Normalizer norm, Event a, Event b) {
        if (a.matchKey.equals(b.matchKey)) return true;
        return norm.normalizeBody(store.objects.get(a.reqBody)).equals(norm.normalizeBody(store.objects.get(b.reqBody)));
    }

    static boolean sameResponse(Turn a, Turn b) {
        return render(a).equals(render(b));
    }

    static String render(Turn t) {
        StringBuilder sb = new StringBuilder();
        if (t.error != null) sb.append("ERROR: ").append(t.error).append('\n');
        if (!t.text.isBlank()) sb.append(t.text.strip()).append('\n');
        for (Turn.ToolCall tc : t.toolCalls) sb.append("→ ").append(tc.name()).append('\n').append(renderInput(tc.input()));
        return sb.toString();
    }

    /** Tool input with multi-line string fields expanded, so file contents diff line by line. */
    static String renderInput(String input) {
        var node = Json.parse(input == null ? "" : input);
        if (node == null || !node.isObject()) return "  " + input + "\n";
        StringBuilder sb = new StringBuilder();
        var canon = Json.canonical(node);
        canon.fieldNames().forEachRemaining(k -> {
            var v = canon.get(k);
            if (v.isTextual() && v.asText().contains("\n")) {
                sb.append("  ").append(k).append(":\n");
                for (String line : LineDiff.lines(v.asText())) sb.append("    | ").append(line).append('\n');
            } else {
                sb.append("  ").append(k).append(": ").append(v.isTextual() ? v.asText() : v.toString()).append('\n');
            }
        });
        return sb.toString();
    }
}
