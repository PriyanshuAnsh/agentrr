package dev.agentrr.cli;

import dev.agentrr.core.CliException;
import dev.agentrr.core.Event;
import dev.agentrr.core.Json;
import dev.agentrr.core.RunMeta;
import dev.agentrr.core.Store;
import dev.agentrr.core.Timeline;
import dev.agentrr.core.Tree;
import dev.agentrr.core.Turn;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ShowCmd {
    static final String HELP = """
            Usage: agentrr show <run> [--turn N] [--full] [--json]

              (no --turn)   one line per model turn: time, model, tokens, cost, tool calls, files changed
              --turn N      full detail for turn N: last message in, model output, tool inputs, file diffs
              --full        don't truncate long text/diffs
              --json        machine-readable timeline
            """;

    private ShowCmd() {}

    public static int run(String[] argv) {
        Args a = Args.parse(argv, 1, Set.of("full", "json", "help"), Set.of("turn"));
        if (a.flag("help")) {
            System.out.print(HELP);
            return 0;
        }
        Store store = Store.locate();
        RunMeta meta = store.loadMeta(store.resolve(a.posOr(0, "last")));
        List<Event> events = store.loadEvents(meta.id);
        List<Timeline.Step> steps = Timeline.build(store, meta, events);

        if (a.flag("json")) {
            System.out.println(Json.pretty(toJson(meta, steps, events)));
            return 0;
        }
        if (a.opt("turn") != null) {
            int n = a.intOpt("turn", 0);
            if (n < 1 || n > steps.size()) throw new CliException("turn must be 1.." + steps.size());
            printTurn(store, steps.get(n - 1), a.flag("full"));
            return 0;
        }
        header(meta, steps, events);
        for (Timeline.Step s : steps) System.out.println(line(store, s));
        return 0;
    }

    static void header(RunMeta meta, List<Timeline.Step> steps, List<Event> events) {
        Timeline.Totals t = Timeline.totals(steps, events);
        System.out.println(Ui.bold(meta.mode + " " + meta.label()) + (meta.sourceRun != null ? Ui.dim(" (replay of " + meta.sourceRun + ")") : ""));
        if (meta.command != null) System.out.println(Ui.dim("  $ " + String.join(" ", meta.command)));
        System.out.printf("  %s · %d turns · in %s (cached %s) · out %s · est. %s · %s · exit %s%n",
                meta.createdAt == null ? "" : meta.createdAt.substring(0, Math.min(19, meta.createdAt.length())).replace('T', ' '),
                steps.size(), Ui.tokens(t.input() + t.cacheRead() + t.cacheWrite()), Ui.tokens(t.cacheRead()),
                Ui.tokens(t.output()), Ui.cost(t.cost()), Ui.duration(t.wallMs()), meta.exitCode);
        if (meta.replayStats != null) System.out.println(Ui.dim("  replay matches: " + meta.replayStats));
        System.out.println();
    }

    static String line(Store store, Timeline.Step s) {
        Turn t = s.turn();
        String num = Ui.bold(Ui.padLeft("#" + s.n(), 4));
        String when = Ui.dim(Ui.padLeft("+" + Ui.duration(s.event().t), 7));
        String model = Ui.pad(t.model == null ? "?" : shortModel(t.model), 16);
        String tok = Ui.padLeft(Ui.tokens(t.totalInput()), 6) + Ui.dim("→") + Ui.pad(Ui.tokens(t.outputTokens), 6);
        String cost = Ui.padLeft(Ui.cost(t.cost()), 8);
        String tag = s.event().replay == null ? "" : switch (s.event().replay) {
            case "exact" -> Ui.green(" =");
            case "fuzzy" -> Ui.yellow(" ≈");
            case "live" -> Ui.blue(" ↗");
            default -> Ui.red(" ✘");
        };
        String action = t.error != null ? Ui.red(t.actionSummary()) : t.toolCalls.isEmpty() ? Ui.dim(t.actionSummary()) : t.actionSummary();
        StringBuilder sb = new StringBuilder(num + tag + " " + when + "  " + model + tok + cost + "  " + action);
        if (!s.changes().isEmpty()) {
            List<String> files = new ArrayList<>();
            for (Tree.Change c : s.changes()) {
                String col = switch (c.type()) {
                    case 'A' -> Ui.green("A");
                    case 'D' -> Ui.red("D");
                    default -> Ui.yellow("M");
                };
                files.add(col + " " + c.path() + Ui.dim(" " + Timeline.changeStat(store.objects, c)));
            }
            sb.append("\n").append(" ".repeat(13)).append(Ui.dim("└ ")).append(String.join(Ui.dim(", "), files));
        }
        return sb.toString();
    }

    static String shortModel(String m) {
        return m.startsWith("claude-") ? m.substring(7) : m;
    }

    static void printTurn(Store store, Timeline.Step s, boolean full) {
        Turn t = s.turn();
        int max = full ? Integer.MAX_VALUE : 40;
        Event e = s.event();
        System.out.println(Ui.bold("Turn #" + s.n()) + Ui.dim("  seq " + e.seq + " · " + e.method + " " + e.path
                + " · HTTP " + e.status + " · " + Ui.duration(e.durationMs) + (e.replay != null ? " · replay " + e.replay : "")));
        System.out.printf("  model %s · %d messages in context · in %s (cache read %s, write %s) · out %s · est. %s · stop %s%n",
                t.model, t.messageCount, Ui.tokens(t.inputTokens), Ui.tokens(t.cacheReadTokens), Ui.tokens(t.cacheWriteTokens),
                Ui.tokens(t.outputTokens), Ui.cost(t.cost()), t.stopReason);
        System.out.println();
        System.out.println(Ui.cyan("▶ last message in"));
        System.out.println(Ui.indent(Ui.truncate(t.lastMessage, max), "  "));
        System.out.println();
        if (t.error != null) System.out.println(Ui.red("✘ " + t.error));
        if (t.thinkingChars > 0) System.out.println(Ui.dim("  (thinking: " + t.thinkingChars + " chars)"));
        if (!t.text.isBlank()) {
            System.out.println(Ui.magenta("◀ model output"));
            System.out.println(Ui.indent(Ui.truncate(t.text.strip(), max), "  "));
            System.out.println();
        }
        for (Turn.ToolCall tc : t.toolCalls) {
            System.out.println(Ui.magenta("◀ tool call ") + Ui.bold(tc.name()));
            var node = Json.parse(tc.input());
            String in = node == null ? tc.input() : Json.pretty(node);
            System.out.println(Ui.indent(Ui.truncate(in, max), "  "));
            System.out.println();
        }
        if (!s.changes().isEmpty()) {
            System.out.println(Ui.yellow("● workspace changes caused by this turn"));
            for (Tree.Change c : s.changes()) {
                System.out.println(Ui.bold("  " + c.type() + " " + c.path()));
                System.out.println(Ui.indent(Ui.colorDiff(Ui.truncate(Timeline.fileDiff(store.objects, c).stripTrailing(), max)), "    "));
            }
        }
    }

    static Map<String, Object> toJson(RunMeta meta, List<Timeline.Step> steps, List<Event> events) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("run", meta);
        Timeline.Totals t = Timeline.totals(steps, events);
        out.put("totals", t);
        List<Map<String, Object>> turns = new ArrayList<>();
        for (Timeline.Step s : steps) {
            Map<String, Object> m = new LinkedHashMap<>();
            Turn tn = s.turn();
            m.put("n", s.n());
            m.put("seq", s.event().seq);
            m.put("t", s.event().t);
            m.put("durationMs", s.event().durationMs);
            m.put("model", tn.model);
            m.put("inputTokens", tn.inputTokens);
            m.put("cacheReadTokens", tn.cacheReadTokens);
            m.put("cacheWriteTokens", tn.cacheWriteTokens);
            m.put("outputTokens", tn.outputTokens);
            m.put("cost", tn.cost());
            m.put("stopReason", tn.stopReason);
            m.put("text", tn.text);
            m.put("toolCalls", tn.toolCalls);
            m.put("error", tn.error);
            m.put("replay", s.event().replay);
            List<Map<String, String>> ch = new ArrayList<>();
            for (Tree.Change c : s.changes()) ch.add(Map.of("type", String.valueOf(c.type()), "path", c.path()));
            m.put("changes", ch);
            turns.add(m);
        }
        out.put("turns", turns);
        return out;
    }
}
