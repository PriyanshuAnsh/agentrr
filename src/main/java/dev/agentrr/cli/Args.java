package dev.agentrr.cli;

import dev.agentrr.core.CliException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Minimal GNU-style parser: --opt value, --opt=value, boolean --flags, positionals, and "--" passthrough. */
public final class Args {
    public final List<String> positional = new ArrayList<>();
    public final List<String> rest = new ArrayList<>();
    private final Map<String, List<String>> opts = new LinkedHashMap<>();
    private final Set<String> flags = new HashSet<>();

    public static Args parse(String[] argv, int from, Set<String> booleanFlags, Set<String> valueOpts) {
        Args a = new Args();
        for (int i = from; i < argv.length; i++) {
            String s = argv[i];
            if (s.equals("--")) {
                for (int j = i + 1; j < argv.length; j++) a.rest.add(argv[j]);
                break;
            }
            if (s.startsWith("--") && s.length() > 2) {
                String name = s.substring(2), value = null;
                int eq = name.indexOf('=');
                if (eq >= 0) {
                    value = name.substring(eq + 1);
                    name = name.substring(0, eq);
                }
                if (booleanFlags.contains(name)) {
                    if (value != null) throw new CliException("--" + name + " takes no value");
                    a.flags.add(name);
                } else if (valueOpts.contains(name)) {
                    if (value == null) {
                        if (i + 1 >= argv.length) throw new CliException("--" + name + " needs a value");
                        value = argv[++i];
                    }
                    a.opts.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
                } else {
                    throw new CliException("unknown option --" + name);
                }
            } else if (s.equals("-h")) {
                a.flags.add("help");
            } else if (s.length() == 2 && s.charAt(0) == '-' && valueOpts.contains(s.substring(1))) {
                if (i + 1 >= argv.length) throw new CliException(s + " needs a value");
                a.opts.computeIfAbsent(s.substring(1), k -> new ArrayList<>()).add(argv[++i]);
            } else {
                a.positional.add(s);
            }
        }
        return a;
    }

    public boolean flag(String name) {
        return flags.contains(name);
    }

    public String opt(String name) {
        List<String> v = opts.get(name);
        return v == null ? null : v.getLast();
    }

    public String opt(String name, String def) {
        String v = opt(name);
        return v == null ? def : v;
    }

    public List<String> opts(String name) {
        return opts.getOrDefault(name, List.of());
    }

    public int intOpt(String name, int def) {
        String v = opt(name);
        if (v == null) return def;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new CliException("--" + name + " expects an integer, got '" + v + "'");
        }
    }

    public double doubleOpt(String name, double def) {
        String v = opt(name);
        if (v == null) return def;
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new CliException("--" + name + " expects a number, got '" + v + "'");
        }
    }

    public String pos(int i, String what) {
        if (i >= positional.size()) throw new CliException("missing argument: " + what);
        return positional.get(i);
    }

    public String posOr(int i, String def) {
        return i < positional.size() ? positional.get(i) : def;
    }
}
