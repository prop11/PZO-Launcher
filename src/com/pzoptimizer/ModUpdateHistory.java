package com.pzoptimizer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongUnaryOperator;
import zombie.core.znet.SteamUtils;
import zombie.core.znet.SteamWorkshop;

final class ModUpdateHistory {
    private static final int LIMIT = 4096;
    private static final int BATCH_SIZE = 4;
    private static final long BATCH_NANOS = 2_000_000;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "PZO-ModAlertHistory");
        thread.setDaemon(true);
        return thread;
    });
    private record Revision(long installed, long read, boolean updated) {}
    private static final class Scan {
        final String ids;
        final String[] tokens;
        final Map<Long, Long> stamps = new LinkedHashMap<>();
        int cursor;

        Scan(String ids) {
            this.ids = ids;
            tokens = ids.split("\\n", LIMIT + 1);
        }
    }
    private final Path file;
    private Map<Long, Revision> history;
    private Scan pending;
    private CompletableFuture<String> scanResult;
    private CompletableFuture<Boolean> readResult;
    private static ModUpdateHistory instance;
    // Last update set the menu toasted; kept here so a Lua reload on returning to the menu doesn't toast it again
    private static String announced = "";

    ModUpdateHistory(Path file) {
        this.file = file;
    }

    static synchronized Object workshop(String request, Object input) {
        try {
            if (instance == null) instance = new ModUpdateHistory(ZomboidDir.sub("PZO").toPath().resolve("mod_updates.tsv"));
            return switch (request) {
                case "start" -> input instanceof String text && text.length() <= 131072
                    && SteamUtils.isSteamModeEnabled() && instance.beginScan(text);
                case "step" -> instance.step(SteamWorkshop.instance::GetItemInstallTimeStamp);
                case "read" -> input instanceof String text && text.length() <= 131072 && instance.queueRead(text);
                case "readAll" -> instance.queueReadAll();
                case "readResult" -> instance.pollRead();
                case "announced" -> {
                    if (input instanceof String text && text.length() <= 131072) announced = text;
                    yield announced;
                }
                default -> null;
            };
        } catch (RuntimeException | LinkageError e) {
            if ("step".equals(request)) instance.pending = null;
            PZOLogger.warn("[ModUpdates] " + e);
            return null;
        }
    }

    boolean beginScan(String ids) {
        if (scanResult != null && !scanResult.isDone()) return false;
        scanResult = null;
        pending = new Scan(ids);
        PZOLogger.info("[ModUpdates] Workshop scan started (" + pending.tokens.length + " entries)");
        return true;
    }

    Object step(LongUnaryOperator installTime) {
        if (scanResult != null) {
            if (!scanResult.isDone()) return false;
            var result = scanResult;
            scanResult = null;
            return result.getNow(null);
        }
        Scan scan = pending;
        if (scan == null) return null;
        long started = System.nanoTime();
        for (int i = 0; i < BATCH_SIZE && scan.cursor < scan.tokens.length; i++) {
            long id = positiveLong(scan.tokens[scan.cursor++]);
            if (id != 0 && !scan.stamps.containsKey(id)) scan.stamps.put(id, installTime.applyAsLong(id));
            if (System.nanoTime() - started >= BATCH_NANOS) break;
        }
        long ms = (System.nanoTime() - started) / 1_000_000;
        if (ms >= 20) PZOLogger.warn("[ModUpdates] Workshop scan batch took " + ms + " ms");
        if (scan.cursor == scan.tokens.length) {
            pending = null;
            scanResult = CompletableFuture.supplyAsync(() -> {
                try {
                    String rows = scan(scan.ids, id -> scan.stamps.getOrDefault(id, 0L));
                    PZOLogger.info("[ModUpdates] Workshop scan complete (" + scan.stamps.size() + " items)");
                    return rows;
                } catch (IOException | RuntimeException e) {
                    PZOLogger.warn("[ModUpdates] Workshop history: " + e);
                    return null;
                }
            }, IO);
        }
        return false;
    }

    boolean queueRead(String rows) {
        if (readResult != null) return false;
        readResult = CompletableFuture.supplyAsync(() -> {
            try {
                return markRead(rows);
            } catch (IOException | RuntimeException e) {
                PZOLogger.warn("[ModUpdates] Workshop read status: " + e);
                return false;
            }
        }, IO);
        return true;
    }

    boolean queueReadAll() {
        if (readResult != null) return false;
        readResult = CompletableFuture.supplyAsync(() -> {
            try {
                return markAllRead();
            } catch (IOException | RuntimeException e) {
                PZOLogger.warn("[ModUpdates] Workshop read status: " + e);
                return false;
            }
        }, IO);
        return true;
    }

    Boolean pollRead() {
        if (readResult == null || !readResult.isDone()) return null;
        var result = readResult;
        readResult = null;
        return result.getNow(false);
    }

    String scan(String ids, LongUnaryOperator installTime) throws IOException {
        load();
        Map<Long, Revision> next = new LinkedHashMap<>(history);
        StringBuilder result = new StringBuilder();
        for (String token : ids.split("\\n", LIMIT + 1)) {
            long id = positiveLong(token);
            if (id == 0) continue;
            long stamp = installTime.applyAsLong(id);
            if (stamp <= 0) continue;
            Revision revision = next.get(id);
            if (revision == null) {
                revision = new Revision(stamp, stamp, false);
            } else if (revision.installed != stamp) {
                revision = new Revision(stamp, 0, true);
            }
            next.put(id, revision);
            if (revision.updated) {
                result.append(id).append('\t').append(stamp).append('\t')
                    .append(revision.read == stamp ? 1 : 0).append('\n');
            }
        }
        save(next);
        return result.toString();
    }

    boolean markRead(String rows) throws IOException {
        load();
        Map<Long, Revision> next = new LinkedHashMap<>(history);
        for (String row : rows.split("\\n", LIMIT + 1)) {
            String[] fields = row.split("\\t", -1);
            if (fields.length != 2) continue;
            long id = positiveLong(fields[0]), stamp = positiveLong(fields[1]);
            Revision revision = history.get(id);
            // A modal may still display the old revision after another scan.
            if (revision != null && revision.updated && revision.installed == stamp) {
                next.put(id, new Revision(stamp, stamp, true));
            }
        }
        save(next);
        return true;
    }

    boolean markAllRead() throws IOException {
        load();
        Map<Long, Revision> next = new LinkedHashMap<>(history);
        next.replaceAll((id, r) -> r.updated && r.read != r.installed ? new Revision(r.installed, r.installed, true) : r);
        save(next);
        return true;
    }

    private void load() throws IOException {
        if (history != null) return;
        Map<Long, Revision> loaded = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            try (var reader = Files.newBufferedReader(file)) {
                for (int i = 0; i < LIMIT; i++) {
                    String row = reader.readLine();
                    if (row == null) break;
                    String[] fields = row.split("\\t", -1);
                    if (fields.length != 4) continue;
                    long id = positiveLong(fields[0]), installed = positiveLong(fields[1]);
                    if (id != 0 && installed != 0) {
                        loaded.put(id, new Revision(installed, positiveLong(fields[2]), fields[3].equals("1")));
                    }
                }
            }
        }
        history = loaded;
    }

    private void save(Map<Long, Revision> next) throws IOException {
        while (next.size() > LIMIT) next.remove(next.keySet().iterator().next());
        if (next.equals(history)) return;
        StringBuilder out = new StringBuilder();
        for (var entry : next.entrySet()) {
            Revision revision = entry.getValue();
            out.append(entry.getKey()).append('\t').append(revision.installed).append('\t')
                .append(revision.read).append('\t').append(revision.updated ? 1 : 0).append('\n');
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        ZomboidConfigMigrator.writeAtomic(file.toFile(), out.toString());
        history = next;
    }

    private static long positiveLong(String value) {
        if (value.isEmpty() || value.length() > 19) return 0;
        try {
            return Math.max(0, Long.parseLong(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
