package dev.agentrr.cli;

import java.util.Locale;

/** Terminal formatting. Colors only when attached to a TTY and NO_COLOR is unset. */
public final class Ui {
    public static final boolean COLOR = System.console() != null && System.getenv("NO_COLOR") == null
            && !"dumb".equals(System.getenv("TERM"));

    private Ui() {}

    private static String c(String code, String s) {
        return COLOR ? "\u001b[" + code + "m" + s + "\u001b[0m" : s;
    }

    public static String bold(String s) { return c("1", s); }
    public static String dim(String s) { return c("2", s); }
    public static String red(String s) { return c("31", s); }
    public static String green(String s) { return c("32", s); }
    public static String yellow(String s) { return c("33", s); }
    public static String blue(String s) { return c("34", s); }
    public static String magenta(String s) { return c("35", s); }
    public static String cyan(String s) { return c("36", s); }

    public static String tokens(long n) {
        if (n < 1000) return Long.toString(n);
        if (n < 1_000_000) return String.format(Locale.ROOT, "%.1fk", n / 1000.0);
        return String.format(Locale.ROOT, "%.2fM", n / 1_000_000.0);
    }

    public static String cost(Double usd) {
        if (usd == null) return "—";
        if (usd < 0.01) return String.format(Locale.ROOT, "$%.4f", usd);
        return String.format(Locale.ROOT, "$%.2f", usd);
    }

    public static String duration(long ms) {
        if (ms < 1000) return ms + "ms";
        if (ms < 60_000) return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
        return String.format(Locale.ROOT, "%dm%02ds", ms / 60_000, (ms / 1000) % 60);
    }

    public static String pad(String s, int w) {
        int visible = s.replaceAll("\u001b\\[[0-9;]*m", "").length();
        return visible >= w ? s : s + " ".repeat(w - visible);
    }

    public static String padLeft(String s, int w) {
        int visible = s.replaceAll("\u001b\\[[0-9;]*m", "").length();
        return visible >= w ? s : " ".repeat(w - visible) + s;
    }

    public static String colorDiff(String unified) {
        if (!COLOR) return unified;
        StringBuilder sb = new StringBuilder();
        for (String line : unified.split("\n", -1)) {
            if (line.startsWith("@@")) sb.append(cyan(line));
            else if (line.startsWith("+")) sb.append(green(line));
            else if (line.startsWith("-")) sb.append(red(line));
            else sb.append(line);
            sb.append('\n');
        }
        return sb.substring(0, Math.max(0, sb.length() - 1));
    }

    public static String indent(String s, String prefix) {
        return prefix + s.replace("\n", "\n" + prefix);
    }

    public static String truncate(String s, int maxLines) {
        String[] lines = s.split("\n", -1);
        if (lines.length <= maxLines) return s;
        return String.join("\n", java.util.Arrays.copyOf(lines, maxLines))
                + "\n" + dim("… " + (lines.length - maxLines) + " more lines (use --full)");
    }
}
