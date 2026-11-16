package dev.agentrr.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** An immutable-by-convention workspace snapshot: relative path -> blob hash. */
public class Tree {
    public TreeMap<String, String> files = new TreeMap<>();
    public TreeSet<String> exec = new TreeSet<>();
    /** Files skipped because they exceeded the size limit (path -> size). */
    public TreeMap<String, Long> skipped = new TreeMap<>();

    public static Tree load(ObjectStore objects, String hash) {
        if (hash == null) return new Tree();
        try {
            return Json.M.readValue(objects.get(hash), Tree.class);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public String save(ObjectStore objects) {
        return objects.put(Json.write(this));
    }

    public record Change(char type, String path, String oldHash, String newHash) {}

    /** Changes needed to go from {@code a} to {@code b}, sorted by path. */
    public static List<Change> diff(Tree a, Tree b) {
        List<Change> out = new ArrayList<>();
        Set<String> all = new TreeSet<>(a.files.keySet());
        all.addAll(b.files.keySet());
        for (String p : all) {
            String x = a.files.get(p), y = b.files.get(p);
            if (x == null) out.add(new Change('A', p, null, y));
            else if (y == null) out.add(new Change('D', p, x, null));
            else if (!x.equals(y)) out.add(new Change('M', p, x, y));
        }
        return out;
    }
}
