package dev.agentrr.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A run as a sequence of model turns. Each step pairs the turn with the workspace changes its
 * tool calls produced: the snapshot taken when turn N+1 was requested (or the final snapshot)
 * minus the snapshot taken when turn N was requested.
 */
public final class Timeline {
    public record Step(int n, Event event, Turn turn, String before, String after, List<Tree.Change> changes) {}

    private Timeline() {}

    public static List<Step> build(Store store, RunMeta meta, List<Event> events) {
        List<Event> llm = events.stream().filter(Event::isLlm).toList();
        Map<String, Tree> trees = new HashMap<>();
        List<Step> out = new ArrayList<>();
        for (int i = 0; i < llm.size(); i++) {
            Event e = llm.get(i);
            String before = e.snapshot;
            String after = i + 1 < llm.size() ? llm.get(i + 1).snapshot : meta.finalSnapshot;
            List<Tree.Change> changes = List.of();
            if (before != null && after != null && !before.equals(after)) {
                changes = Tree.diff(tree(store, trees, before), tree(store, trees, after));
            }
            out.add(new Step(i + 1, e, Turn.of(store.objects, e), before, after, changes));
        }
        return out;
    }

    private static Tree tree(Store store, Map<String, Tree> cache, String h) {
        return cache.computeIfAbsent(h, k -> Tree.load(store.objects, k));
    }

    public record Totals(long input, long output, long cacheRead, long cacheWrite, Double cost, long wallMs) {}

    public static Totals totals(List<Step> steps, List<Event> events) {
        long in = 0, out = 0, cr = 0, cw = 0;
        double cost = 0;
        boolean known = !steps.isEmpty();
        for (Step s : steps) {
            in += s.turn().inputTokens;
            out += s.turn().outputTokens;
            cr += s.turn().cacheReadTokens;
            cw += s.turn().cacheWriteTokens;
            Double c = s.turn().cost();
            if (c == null) known = false;
            else cost += c;
        }
        long wall = 0;
        for (Event e : events) wall = Math.max(wall, e.t + e.durationMs);
        Double total = known || cost > 0 ? Double.valueOf(cost) : null; // partial sum if some models are unpriced
        return new Totals(in, out, cr, cw, total, wall);
    }

    /** "+12 -3" line stats for a file change; empty for binary or oversized files. */
    public static String changeStat(ObjectStore objects, Tree.Change c) {
        byte[] a = c.oldHash() == null ? new byte[0] : objects.get(c.oldHash());
        byte[] b = c.newHash() == null ? new byte[0] : objects.get(c.newHash());
        if (LineDiff.isBinary(a) || LineDiff.isBinary(b)) return "binary";
        int[] st = LineDiff.stat(new String(a, java.nio.charset.StandardCharsets.UTF_8), new String(b, java.nio.charset.StandardCharsets.UTF_8));
        if (st[0] < 0) return "large";
        return "+" + st[0] + " -" + st[1];
    }

    public static String fileDiff(ObjectStore objects, Tree.Change c) {
        byte[] a = c.oldHash() == null ? new byte[0] : objects.get(c.oldHash());
        byte[] b = c.newHash() == null ? new byte[0] : objects.get(c.newHash());
        if (LineDiff.isBinary(a) || LineDiff.isBinary(b)) return "(binary file differs)\n";
        return LineDiff.unified(new String(a, java.nio.charset.StandardCharsets.UTF_8),
                new String(b, java.nio.charset.StandardCharsets.UTF_8), 3);
    }
}
