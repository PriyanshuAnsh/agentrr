package dev.agentrr.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Myers O(ND) line diff with unified-format rendering. */
public final class LineDiff {
    public enum Op { EQ, DEL, INS }

    public record Edit(Op op, String line, int aLine, int bLine) {}

    private static final int MAX_LINES = 20_000;

    private LineDiff() {}

    public static List<String> lines(String s) {
        if (s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(Arrays.asList(s.split("\n", -1)));
        if (out.getLast().isEmpty()) out.removeLast();
        return out;
    }

    public static List<Edit> diff(List<String> a, List<String> b) {
        int n = a.size(), m = b.size();
        if (n + m > MAX_LINES) throw new IllegalArgumentException("too large to diff");
        int max = n + m;
        int off = max + 1;
        int[] v = new int[2 * max + 3];
        List<int[]> trace = new ArrayList<>();
        outer:
        for (int d = 0; d <= max; d++) {
            trace.add(v.clone());
            for (int k = -d; k <= d; k += 2) {
                int x = (k == -d || (k != d && v[off + k - 1] < v[off + k + 1])) ? v[off + k + 1] : v[off + k - 1] + 1;
                int y = x - k;
                while (x < n && y < m && a.get(x).equals(b.get(y))) {
                    x++;
                    y++;
                }
                v[off + k] = x;
                if (x >= n && y >= m) break outer;
            }
        }
        List<Edit> edits = new ArrayList<>();
        int x = n, y = m;
        for (int d = trace.size() - 1; d >= 0; d--) {
            int[] tv = trace.get(d);
            int k = x - y;
            int prevK = (k == -d || (k != d && tv[off + k - 1] < tv[off + k + 1])) ? k + 1 : k - 1;
            int prevX = tv[off + prevK];
            int prevY = prevX - prevK;
            while (x > prevX && y > prevY) {
                edits.add(new Edit(Op.EQ, a.get(x - 1), x, y));
                x--;
                y--;
            }
            if (d > 0) {
                if (x == prevX) edits.add(new Edit(Op.INS, b.get(y - 1), x, y));
                else edits.add(new Edit(Op.DEL, a.get(x - 1), x, y));
            }
            x = prevX;
            y = prevY;
        }
        Collections.reverse(edits);
        return edits;
    }

    /** Unified diff body (hunks only, no file headers). Empty string if identical. */
    public static String unified(String a, String b, int context) {
        List<String> la = lines(a), lb = lines(b);
        List<Edit> edits;
        try {
            edits = diff(la, lb);
        } catch (IllegalArgumentException e) {
            return "@@ file too large to diff (" + la.size() + " -> " + lb.size() + " lines) @@\n";
        }
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < edits.size()) {
            if (edits.get(i).op == Op.EQ) {
                i++;
                continue;
            }
            int start = Math.max(0, i - context);
            int end = i;
            // extend hunk while changes are within 2*context of each other
            int lastChange = i;
            while (end < edits.size()) {
                if (edits.get(end).op != Op.EQ) lastChange = end;
                else if (end - lastChange > 2 * context) break;
                end++;
            }
            end = Math.min(edits.size(), lastChange + context + 1);
            int aStart = 0, bStart = 0, aCount = 0, bCount = 0;
            boolean first = true;
            StringBuilder body = new StringBuilder();
            for (int j = start; j < end; j++) {
                Edit e = edits.get(j);
                if (first) {
                    aStart = e.op == Op.INS ? e.aLine + 1 : e.aLine;
                    bStart = e.op == Op.DEL ? e.bLine + 1 : e.bLine;
                    first = false;
                }
                switch (e.op) {
                    case EQ -> { body.append(' ').append(e.line).append('\n'); aCount++; bCount++; }
                    case DEL -> { body.append('-').append(e.line).append('\n'); aCount++; }
                    case INS -> { body.append('+').append(e.line).append('\n'); bCount++; }
                }
            }
            if (aCount == 0) aStart--;
            if (bCount == 0) bStart--;
            out.append("@@ -").append(aStart).append(',').append(aCount)
                    .append(" +").append(bStart).append(',').append(bCount).append(" @@\n").append(body);
            i = end;
        }
        return out.toString();
    }

    public static boolean isBinary(byte[] data) {
        int n = Math.min(data.length, 8000);
        for (int i = 0; i < n; i++) if (data[i] == 0) return true;
        return false;
    }

    /** Counts of (+added, -removed) lines. */
    public static int[] stat(String a, String b) {
        int add = 0, del = 0;
        try {
            for (Edit e : diff(lines(a), lines(b))) {
                if (e.op == Op.INS) add++;
                else if (e.op == Op.DEL) del++;
            }
        } catch (IllegalArgumentException e) {
            return new int[]{-1, -1};
        }
        return new int[]{add, del};
    }
}
