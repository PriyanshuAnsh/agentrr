package dev.agentrr;

import dev.agentrr.core.ObjectStore;
import dev.agentrr.core.Snapshotter;
import dev.agentrr.core.Tree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotterTest {
    @TempDir
    Path tmp;

    @Test
    void snapshotDiffAndMaterializeRoundTrip() throws Exception {
        Path ws = Files.createDirectories(tmp.resolve("ws"));
        ObjectStore objects = new ObjectStore(tmp.resolve("objects"));
        Files.writeString(ws.resolve("a.txt"), "one\n");
        Files.createDirectories(ws.resolve("src"));
        Files.writeString(ws.resolve("src/b.txt"), "two\n");
        Files.createDirectories(ws.resolve("node_modules/x"));
        Files.writeString(ws.resolve("node_modules/x/big.js"), "ignored");

        Snapshotter snap = new Snapshotter(ws, objects);
        String s1 = snap.snapshot();
        assertEquals(s1, snap.snapshot(), "unchanged workspace must hash identically");

        Files.writeString(ws.resolve("a.txt"), "ONE\n");
        Files.delete(ws.resolve("src/b.txt"));
        Files.writeString(ws.resolve("c.txt"), "three\n");
        String s2 = snap.snapshot();

        Tree t1 = Tree.load(objects, s1), t2 = Tree.load(objects, s2);
        assertFalse(t1.files.containsKey("node_modules/x/big.js"));
        List<Tree.Change> d = Tree.diff(t1, t2);
        assertEquals(List.of("M a.txt", "A c.txt", "D src/b.txt"),
                d.stream().map(c -> c.type() + " " + c.path()).toList());

        Path out = tmp.resolve("out");
        Snapshotter.materialize(objects, t1, out, null);
        assertEquals("one\n", Files.readString(out.resolve("a.txt")));
        Snapshotter.materialize(objects, t2, out, t1); // incremental hop
        assertEquals("ONE\n", Files.readString(out.resolve("a.txt")));
        assertFalse(Files.exists(out.resolve("src/b.txt")));
        assertTrue(Files.exists(out.resolve("c.txt")));
        assertEquals(s2, new Snapshotter(out, objects).snapshot(), "materialized tree must re-snapshot identically");
    }
}
