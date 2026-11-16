package dev.agentrr.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Captures the workspace as a {@link Tree}. Uses {@code git ls-files} when the workspace
 * is a git repo (respects .gitignore), otherwise walks the directory skipping common
 * dependency/build folders. A (size, mtime) stat cache means unchanged files are never
 * re-read, so snapshotting on every model turn costs one stat per file.
 */
public final class Snapshotter {
    public static final Set<String> DEFAULT_IGNORES = Set.of(
            ".git", Store.DIR, "node_modules", "target", "build", "dist", ".venv", "venv",
            "__pycache__", ".idea", ".gradle", ".next", ".cache", ".DS_Store", ".pytest_cache", ".mypy_cache");

    private record Stat(long size, long mtime, String hash) {}

    private final Path workspace;
    private final ObjectStore objects;
    private final long maxFileBytes;
    private final Map<String, Stat> cache = new HashMap<>();
    private final boolean git;

    public Snapshotter(Path workspace, ObjectStore objects) {
        this(workspace, objects, 8L * 1024 * 1024);
    }

    public Snapshotter(Path workspace, ObjectStore objects, long maxFileBytes) {
        this.workspace = workspace.toAbsolutePath().normalize();
        this.objects = objects;
        this.maxFileBytes = maxFileBytes;
        this.git = isGitRepo(this.workspace);
    }

    public synchronized String snapshot() {
        Tree tree = new Tree();
        for (String rel : listFiles()) {
            Path f = workspace.resolve(rel);
            try {
                if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                BasicFileAttributes attrs = Files.readAttributes(f, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                long size = attrs.size();
                if (size > maxFileBytes) {
                    tree.skipped.put(rel, size);
                    continue;
                }
                long mtime = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS);
                Stat st = cache.get(rel);
                String h;
                if (st != null && st.size == size && st.mtime == mtime) {
                    h = st.hash;
                } else {
                    h = objects.put(Files.readAllBytes(f));
                    cache.put(rel, new Stat(size, mtime, h));
                }
                tree.files.put(rel, h);
                if (Files.isExecutable(f)) tree.exec.add(rel);
            } catch (IOException e) {
                // File vanished or unreadable mid-snapshot: the agent is mutating it. Skip it.
            }
        }
        return tree.save(objects);
    }

    List<String> listFiles() {
        if (git) {
            List<String> out = gitListFiles();
            if (out != null) return out;
        }
        List<String> out = new ArrayList<>();
        try {
            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(workspace) && DEFAULT_IGNORES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !DEFAULT_IGNORES.contains(file.getFileName().toString())) {
                        out.add(relative(file));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    private String relative(Path file) {
        return workspace.relativize(file).toString().replace('\\', '/');
    }

    private List<String> gitListFiles() {
        try {
            Process p = new ProcessBuilder("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard")
                    .directory(workspace.toFile()).redirectErrorStream(false).start();
            byte[] outBytes = p.getInputStream().readAllBytes();
            if (p.waitFor() != 0) return null;
            List<String> out = new ArrayList<>();
            for (String s : new String(outBytes, StandardCharsets.UTF_8).split("\0")) {
                if (s.isEmpty() || s.startsWith(Store.DIR + "/")) continue;
                out.add(s);
            }
            return out;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static boolean isGitRepo(Path ws) {
        if (!Files.isDirectory(ws.resolve(".git")) && !Files.isRegularFile(ws.resolve(".git"))) return false;
        try {
            Process p = new ProcessBuilder("git", "--version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Writes {@code target} into {@code dir}. If {@code current} describes what is already in
     * {@code dir}, only the difference is applied (used by bisect to hop between states fast).
     */
    public static void materialize(ObjectStore objects, Tree target, Path dir, Tree current) {
        try {
            Files.createDirectories(dir);
            Tree from = current == null ? new Tree() : current;
            for (Tree.Change c : Tree.diff(from, target)) {
                Path f = safeResolve(dir, c.path());
                if (c.type() == 'D') {
                    Files.deleteIfExists(f);
                    continue;
                }
                Files.createDirectories(f.getParent());
                Files.write(f, objects.get(c.newHash()));
            }
            for (String p : target.files.keySet()) {
                boolean wantExec = target.exec.contains(p);
                boolean hadExec = current != null && current.exec.contains(p) && current.files.containsKey(p);
                if (wantExec != hadExec || current == null) setExecutable(safeResolve(dir, p), wantExec);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path safeResolve(Path dir, String rel) {
        Path f = dir.resolve(rel).normalize();
        if (!f.startsWith(dir.normalize())) throw new CliException("refusing to write outside target dir: " + rel);
        return f;
    }

    private static void setExecutable(Path f, boolean exec) {
        try {
            Set<PosixFilePermission> perms = Files.getPosixFilePermissions(f);
            if (exec) {
                perms.add(PosixFilePermission.OWNER_EXECUTE);
                perms.add(PosixFilePermission.GROUP_EXECUTE);
            } else {
                perms.remove(PosixFilePermission.OWNER_EXECUTE);
                perms.remove(PosixFilePermission.GROUP_EXECUTE);
                perms.remove(PosixFilePermission.OTHERS_EXECUTE);
            }
            Files.setPosixFilePermissions(f, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystem: executable bit is best-effort.
        }
    }
}
