package dev.agentrr.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Content-addressed blob store (git-style). Blobs are keyed by the SHA-256 of their
 * uncompressed bytes, gzip-compressed on disk and sharded by the first two hex chars.
 * Writing the same content twice is a no-op, which is what makes per-turn workspace
 * snapshots cheap.
 */
public final class ObjectStore {
    private final Path root;

    public ObjectStore(Path root) {
        this.root = root;
    }

    public String put(byte[] data) {
        String h = Hash.sha256(data);
        Path p = path(h);
        if (Files.exists(p)) return h;
        try {
            Files.createDirectories(p.getParent());
            Path tmp = Files.createTempFile(p.getParent(), ".tmp-", "");
            try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(tmp))) {
                out.write(data);
            }
            try {
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE);
            } catch (FileAlreadyExistsException | AtomicMoveNotSupportedException e) {
                if (Files.exists(p)) Files.deleteIfExists(tmp);
                else Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
            }
            return h;
        } catch (IOException e) {
            throw new UncheckedIOException("writing object " + h, e);
        }
    }

    public String put(String s) {
        return put(s.getBytes(StandardCharsets.UTF_8));
    }

    public byte[] get(String hash) {
        if (hash == null) return new byte[0];
        try (InputStream in = new GZIPInputStream(Files.newInputStream(path(hash)))) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            in.transferTo(bos);
            return bos.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException("reading object " + hash, e);
        }
    }

    public String getString(String hash) {
        return new String(get(hash), StandardCharsets.UTF_8);
    }

    public boolean has(String hash) {
        return hash != null && Files.exists(path(hash));
    }

    private Path path(String h) {
        return root.resolve(h.substring(0, 2)).resolve(h.substring(2));
    }
}
