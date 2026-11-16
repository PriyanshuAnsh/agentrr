package dev.agentrr;

import dev.agentrr.core.LineDiff;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LineDiffTest {
    @Test
    void identicalProducesNoHunks() {
        assertEquals("", LineDiff.unified("a\nb\nc\n", "a\nb\nc\n", 3));
    }

    @Test
    void singleLineChange() {
        String d = LineDiff.unified("a\nb\nc\n", "a\nB\nc\n", 1);
        assertEquals("@@ -1,3 +1,3 @@\n a\n-b\n+B\n c\n", d);
    }

    @Test
    void addToEmptyAndDeleteAll() {
        assertEquals("@@ -0,0 +1,2 @@\n+x\n+y\n", LineDiff.unified("", "x\ny\n", 3));
        assertEquals("@@ -1,2 +0,0 @@\n-x\n-y\n", LineDiff.unified("x\ny\n", "", 3));
    }

    @Test
    void distantChangesProduceSeparateHunks() {
        StringBuilder a = new StringBuilder(), b = new StringBuilder();
        for (int i = 0; i < 30; i++) {
            a.append(i).append('\n');
            b.append(i == 2 ? "two" : i == 25 ? "twenty-five" : String.valueOf(i)).append('\n');
        }
        String d = LineDiff.unified(a.toString(), b.toString(), 3);
        assertEquals(2, d.lines().filter(l -> l.startsWith("@@")).count());
        assertTrue(d.contains("@@ -23,7 +23,7 @@"), d);
    }

    @Test
    void editScriptIsMinimal() {
        assertArrayEquals(new int[]{1, 1}, LineDiff.stat("a\nb\nc\nd\n", "a\nc\nd\ne\n"));
    }
}
