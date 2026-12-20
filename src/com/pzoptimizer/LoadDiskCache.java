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
    // Waiting writes hold copies on the heap: a sixteenth of it at most, so a 3 GB heap queues under 200 MB
    private static final long QUEUE_LIMIT = Math.min(256L << 20, Runtime.getRuntime().maxMemory() / 16);
    private static final java.util.concurrent.atomic.AtomicLong queuedBytes = new java.util.concurrent.atomic.AtomicLong();
    // One quiet thread for all writes, so nobody on the loading screen waits for the disk
    private static final java.util.concurrent.ThreadPoolExecutor WRITER = new java.util.concurrent.ThreadPoolExecutor(1, 1, 5,
        java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
            Thread t = new Thread(r, "PZO-CacheWriter");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
    static { WRITER.allowCoreThreadTimeOut(true); }

    private final String name;
    private final long limit;
    private final String extension;
    private final LongAdder hits = new LongAdder(), misses = new LongAdder();
    // What's in the folder, read once at the first write. Only touched under this object's lock
    private java.util.Map<Path, Entry> index;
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

    /** Writes the entry later, off the caller's thread. Too much waiting already: it's written right here instead. */
    void saveLater(Path file, long bytes, Payload payload) {
        if (bytes > limit || full(bytes)) return;
        if (queuedBytes.addAndGet(bytes) > QUEUE_LIMIT) {
            queuedBytes.addAndGet(-bytes);
            save(file, payload);
            return;
        }
        WRITER.execute(() -> {
            try {
                save(file, payload);
            } finally {
                queuedBytes.addAndGet(-bytes);
            }
        });
    }

    // Nothing old enough to drop and no room left: writing it would be wasted work
    private synchronized boolean full(long bytes) {
        if (index == null) return false;
        long cutoff = System.currentTimeMillis() - KEEP_MS;
        for (Entry e : index.values()) if (e.modified >= cutoff) bytes += e.size;
        return bytes > limit;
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
        long size = bytes;
        if (bytes > limit) return;
        if (index == null) index = list(file.getParent(), temp);
        for (Entry e : index.values()) if (!e.path.equals(file)) bytes += e.size;
        if (bytes > limit) {
            // Keep recently used entries so a pack larger than the budget cannot evict itself every launch.
            long cutoff = System.currentTimeMillis() - KEEP_MS;
            var old = new java.util.ArrayList<Entry>();
            for (Entry e : index.values()) {
                if (e.path.equals(file) || e.modified >= cutoff) continue;
                // A read this session may have renewed it since I listed the folder
                Entry now = entry(e.path);
                if (now == null || now.modified < cutoff) old.add(e);
                else index.put(e.path, now);
            }
            long reclaimable = 0;
            for (Entry e : old) reclaimable += e.size;
            if (bytes - reclaimable > limit) return;
            old.sort(Comparator.comparingLong(Entry::modified));
            for (Entry e : old) {
                if (bytes <= limit) break;
                Files.deleteIfExists(e.path);
                index.remove(e.path);
                bytes -= e.size;
            }
        }
        // An incomplete write is never published, even on filesystems without atomic moves.
        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        index.put(file, new Entry(file, size, System.currentTimeMillis()));
    }

    private java.util.Map<Path, Entry> list(Path dir, Path current) throws IOException {
        var found = new java.util.HashMap<Path, Entry>();
        long stale = System.currentTimeMillis() - KEEP_MS;
        try (var entries = Files.newDirectoryStream(dir)) {
            for (Path p : entries) {
                String file = p.getFileName().toString();
                Entry e = p.equals(current) ? null : entry(p);
                if (e == null) continue;
                if (file.endsWith(extension)) found.put(p, e);
                // Left behind by a game that was closed in the middle of a write
                else if (file.startsWith("pending-") && file.endsWith(".tmp") && e.modified < stale) Files.deleteIfExists(p);
            }
        }
        return found;
    }

    private static Entry entry(Path p) {
        try {
            var attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return attrs.isRegularFile() ? new Entry(p, attrs.size(), attrs.lastModifiedTime().toMillis()) : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Drops the folders of caches older builds made and nothing reads any more. Only plain files directly in them. */
    static void dropOldFolders(String... names) {
        WRITER.execute(() -> {
            long freed = 0;
            for (String old : names) {
                Path dir = ZomboidDir.sub("PZO/cache/" + old).toPath();
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                try (var entries = Files.newDirectoryStream(dir)) {
                    for (Path p : entries) {
                        Entry e = entry(p);
                        if (e != null && Files.deleteIfExists(p)) freed += e.size;
                    }
                } catch (IOException | RuntimeException ignored) {}
                try { Files.deleteIfExists(dir); } catch (IOException | RuntimeException ignored) {}
            }
            if (freed > 0) PZOLogger.info("[LoadDiskCache] " + (freed >> 20) + " MB of unused old cache files removed");
        });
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
