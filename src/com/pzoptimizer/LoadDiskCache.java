package com.pzoptimizer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.CheckedOutputStream;

final class LoadDiskCache {
    private static final String REVISION = revision();
    private static final long KEEP_MS = 24 * 60 * 60 * 1000L;
    private final String name;
    private final long limit;
    private final String extension;
    private final LongAdder hits = new LongAdder(), misses = new LongAdder();
    private final LongAdder readNs = new LongAdder(), decodeNs = new LongAdder(), writeNs = new LongAdder();

    LoadDiskCache(String name, long limit, String extension) {
        this.name = name;
        this.limit = limit;
        this.extension = extension;
    }

    private static String revision() {
        try {
            return (String) zombie.GitVersion.class.getField("REVISION").get(null);
        } catch (ReflectiveOperationException | LinkageError e) {
            return null;
        }
    }

    static MessageDigest digest(String format) {
        if (REVISION == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((REVISION + ":" + format + ":").getBytes(StandardCharsets.US_ASCII));
            return digest;
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    Path entry(byte[] key) {
        return ZomboidDir.sub("PZO/cache/" + name).toPath().resolve(HexFormat.of().formatHex(key) + extension);
    }

    Input open(Path file) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        if (!attrs.isRegularFile() || attrs.size() > limit) throw new IOException("Invalid cache file");
        return new Input(new CheckedInputStream(new BufferedInputStream(Files.newInputStream(file)), new CRC32()),
            file, attrs.lastModifiedTime().toMillis());
    }

    static final class Input extends DataInputStream {
        private final CheckedInputStream checked;
        private final Path path;
        private final long modified;

        Input(CheckedInputStream input, Path path, long modified) {
            super(input);
            checked = input;
            this.path = path;
            this.modified = modified;
        }

        void verify() throws IOException {
            long checksum = checked.getChecksum().getValue();
            if (readInt() != (int) checksum || read() != -1) throw new IOException("Cache checksum mismatch");
            long now = System.currentTimeMillis();
            if (now - modified >= KEEP_MS / 2) {
                try { Files.setLastModifiedTime(path, FileTime.fromMillis(now)); } catch (IOException | RuntimeException ignored) {}
            }
        }
    }

    interface Payload {
        void write(DataOutputStream output) throws IOException;
    }

    void save(Path file, Payload payload) {
        long start = System.nanoTime();
        Path temp = null;
        try {
            Path dir = Files.createDirectories(file.getParent());
            temp = Files.createTempFile(dir, "pending-", ".tmp");
            try (var output = new BufferedOutputStream(Files.newOutputStream(temp))) {
                var checksum = new CRC32();
                payload.write(new DataOutputStream(new CheckedOutputStream(output, checksum)));
                new DataOutputStream(output).writeInt((int) checksum.getValue());
            }
            publish(temp, file);
        } catch (IOException | RuntimeException ignored) {
            // Cache failures leave the normal loader usable.
        } finally {
            if (temp != null) {
                try { Files.deleteIfExists(temp); } catch (IOException | RuntimeException ignored) {}
            }
            writeNs.add(System.nanoTime() - start);
        }
    }

    private synchronized void publish(Path temp, Path file) throws IOException {
        long bytes = Files.size(temp);
        if (bytes > limit) return;
        try (var entries = Files.list(file.getParent())) {
            var existing = entries.filter(p -> p.getFileName().toString().endsWith(extension))
                .filter(p -> !p.equals(file)).map(p -> {
                    try {
                        var attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        return attrs.isRegularFile() ? new Entry(p, attrs.size(), attrs.lastModifiedTime().toMillis()) : null;
                    } catch (IOException ignored) {
                        return null;
                    }
                }).filter(java.util.Objects::nonNull)
                .sorted(Comparator.comparingLong(Entry::modified)).toList();
            // Keep recently used entries so a pack larger than the budget cannot evict itself every launch.
            long cutoff = System.currentTimeMillis() - KEEP_MS;
            long reclaimable = 0;
            for (Entry e : existing) {
                bytes += e.size;
                if (e.modified < cutoff) reclaimable += e.size;
            }
            if (bytes - reclaimable > limit) return;
            for (Entry e : existing) {
                if (bytes <= limit || e.modified >= cutoff) break;
                if (Files.deleteIfExists(e.path)) bytes -= e.size;
            }
            if (bytes > limit) return;
        }
        // An incomplete write is never published, even on filesystems without atomic moves.
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private record Entry(Path path, long size, long modified) {}


    void hit(long elapsed) {
        hits.increment();
        readNs.add(elapsed);
    }

    void miss(long elapsed) {
        misses.increment();
        decodeNs.add(elapsed);
    }

    void logStats() {
        long h = hits.sum(), m = misses.sum();
        if (h + m == 0) return;
        PZOLogger.info("[" + name + "] " + h + " hits, " + m + " misses, "
            + readNs.sum() / 1_000_000 + " ms warm reads, " + decodeNs.sum() / 1_000_000
            + " ms cold reads/decodes, " + writeNs.sum() / 1_000_000 + " ms cache writes (total worker time)");
    }
}
