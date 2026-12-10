package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import se.krka.kahlua.j2se.J2SEPlatform;
import se.krka.kahlua.vm.KahluaTable;
import zombie.GameWindow;
import zombie.ZomboidFileSystem;
import zombie.core.skinnedmodel.visual.ItemVisuals;
import zombie.gameStates.MainScreenState;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.scripting.ScriptManager;
import zombie.scripting.objects.ItemBodyLocation;
import zombie.scripting.objects.ResourceLocation;
import zombie.world.ItemInfo;
import zombie.world.WorldDictionary;

public final class WorldSaveRepair {
    private static final String HOOK = "com/pzoptimizer/WorldSaveRepair";
    private static final String FILE = "WorldDictionary.bin";
    private static final int MAX_DICTIONARY = 5 << 20;
    private static final DateTimeFormatter BACKUP_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);
    private static final String VISUALS = "zombie/core/skinnedmodel/visual/ItemVisuals";
    private static final String SLOT = "zombie/scripting/objects/ItemBodyLocation";
    private static final String LOCATION = "zombie/scripting/objects/ResourceLocation";
    private static Prepared previewed;
    private static volatile Prepared queued;
    private static Prepared starting;
    private static volatile Prepared active;
    private static volatile Job job;
    private static volatile String state = "idle";
    private static final AtomicInteger VISUALS_REMOVED = new AtomicInteger(), SLOTS_SKIPPED = new AtomicInteger();

    private WorldSaveRepair() {}

    record Prepared(Path save, String id, String dictionaryHash, String modsHash) {}
    private record Entry(String name, String mod, boolean removed, boolean vanilla) {}
    private record Dictionary(int next, List<Entry> items, List<Entry> entities) {}
    private static final class Job {
        final Prepared request;
        volatile boolean done;
        Path backup;
        Job(Prepared request) { this.request = request; }
    }

    static Object menu(String action, Object argument) {
        if (!inMenu()) return Boolean.FALSE;
        if (job != null && job.done) finishBackup();
        try {
            return switch (action) {
                case "list" -> saves();
                case "preview" -> preview(argument instanceof String id ? id : "");
                case "prepare" -> prepare(argument instanceof String id ? id : "");
                case "cancel" -> cancel();
                case "status" -> status();
                default -> Boolean.FALSE;
            };
        } catch (IOException | RuntimeException e) {
            if ("preview".equals(action)) previewed = null;
            PZOLogger.warn("[WorldSaveRepair] " + action + ": " + e.getMessage());
            KahluaTable result = table();
            result.rawset("state", "error");
            return result;
        }
    }

    private static boolean inMenu() {
        return !GameClient.client && !GameServer.server && GameWindow.states != null
            && GameWindow.states.current instanceof MainScreenState;
    }

    private static KahluaTable table() {
        return J2SEPlatform.getInstance().newTable();
    }

    private static Path savesRoot() {
        return ZomboidDir.sub("Saves").toPath().toAbsolutePath().normalize();
    }

    static Path select(Path root, String id, boolean multiplayer) throws IOException {
        String[] parts = id.split("/", -1);
        if (parts.length != 2 || multiplayer != parts[0].equalsIgnoreCase("Multiplayer")) {
            throw new IOException("Invalid save selection");
        }
        for (String part : parts) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.indexOf('\\') >= 0 || part.indexOf(':') >= 0) {
                throw new IOException("Invalid save selection");
            }
        }
        Path mode = root.resolve(parts[0]);
        Path save = mode.resolve(parts[1]);
        if (!Files.isDirectory(mode, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(save, LinkOption.NOFOLLOW_LINKS)
            || !save.toRealPath().equals(root.toRealPath().resolve(parts[0]).resolve(parts[1]))
            || !Files.isRegularFile(save.resolve(FILE), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Save dictionary unavailable");
        }
        return save;
    }

    private static KahluaTable saves() throws IOException {
        KahluaTable result = table();
        Path root = savesRoot();
        if (!Files.isDirectory(root)) return result;
        List<String> ids = new ArrayList<>();
        try (var paths = Files.find(root, 2, (p, a) -> a.isDirectory() && root.relativize(p).getNameCount() == 2)) {
            paths.forEach(path -> {
                String id = root.relativize(path).toString().replace('\\', '/');
                try {
                    select(root, id, false);
                    ids.add(id);
                } catch (IOException | RuntimeException ignored) {}
            });
        }
        ids.sort(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < ids.size(); i++) result.rawset(i + 1, ids.get(i));
        return result;
    }

    private static KahluaTable preview(String id) throws IOException {
        Path save = select(savesRoot(), id, false);
        byte[] bytes = dictionaryBytes(save);
        Path modsFile = save.resolve("mods.txt");
        if (Files.exists(modsFile, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(modsFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid save mod list");
        }
        String modsHash = optionalHash(modsFile);
        List<String> mods = ModLists.activeModsFile(modsFile.toFile());
        if (!modsHash.equals(optionalHash(modsFile))) throw new IOException("Save mod list changed during preview");
        KahluaTable result = previewTable(parse(bytes), mods);
        previewed = new Prepared(save, id, hash(bytes), modsHash);
        return result;
    }

    static Prepared serverSnapshot(Path save, String id) throws IOException {
        byte[] bytes = dictionaryBytes(save);
        parse(bytes);
        return new Prepared(save, id, hash(bytes), optionalHash(save.resolve("mods.txt")));
    }

    static String serverPreview(Path save, List<String> mods) throws IOException {
        Dictionary dictionary = parse(dictionaryBytes(save));
        Set<String> selectedMods = selectedMods(mods);
        return count(dictionary.items, selectedMods, mods != null) + " item candidates, "
            + count(dictionary.entities, selectedMods, mods != null) + " entity candidates, "
            + (Short.MAX_VALUE - dictionary.next) + " registry IDs left.";
    }

    private static Set<String> selectedMods(List<String> mods) {
        Set<String> selectedMods = new HashSet<>();
        if (mods != null) for (String mod : mods) selectedMods.add(mod.toLowerCase(Locale.ROOT));
        return selectedMods;
    }

    private static KahluaTable previewTable(Dictionary dictionary, List<String> mods) {
        Set<String> selectedMods = selectedMods(mods);
        long items = count(dictionary.items, selectedMods, mods != null);
        long entities = count(dictionary.entities, selectedMods, mods != null);
        KahluaTable result = table();
        result.rawset("state", "preview");
        result.rawset("items", (double) items);
        result.rawset("entities", (double) entities);
        result.rawset("remaining", (double) (Short.MAX_VALUE - dictionary.next));
        KahluaTable examples = table();
        int index = 1;
        for (Entry entry : dictionary.items) {
            if (!isCandidate(entry, selectedMods, mods != null)) continue;
            examples.rawset(index++, entry.name + " (" + entry.mod + ")");
            if (index > 40) break;
        }
        result.rawset("examples", examples);
        return result;
    }

    private static long count(List<Entry> entries, Set<String> mods, boolean haveModList) {
        return entries.stream().filter(e -> isCandidate(e, mods, haveModList)).count();
    }

    private static boolean isCandidate(Entry e, Set<String> mods, boolean haveModList) {
        return !e.vanilla && (e.removed || haveModList && !mods.contains(e.mod.toLowerCase(Locale.ROOT)));
    }

    private static byte[] dictionaryBytes(Path save) throws IOException {
        Path path = save.resolve(FILE);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing dictionary");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_DICTIONARY + 1);
            if (bytes.length > MAX_DICTIONARY) throw new IOException("Dictionary exceeds supported size");
            return bytes;
        }
    }

    private static Dictionary parse(byte[] bytes) throws IOException {
        try {
            ByteBuffer input = ByteBuffer.wrap(bytes);
            if (input.getInt() != 1) throw new IOException("Unsupported world dictionary version");
            int next = input.getShort();
            if (next < 0) throw new IOException("Invalid registry counter");
            input.get();
            input.getInt();
            List<String> mods = strings(input), modules = strings(input);
            Set<Integer> ids = new HashSet<>();
            List<Entry> items = entries(input, mods, modules, ids, next);
            List<Entry> entities = entries(input, mods, modules, ids, next);
            return new Dictionary(next, items, entities);
        } catch (RuntimeException e) {
            throw new IOException("Unreadable world dictionary", e);
        }
    }

    private static int count(ByteBuffer input, int limit) throws IOException {
        int n = input.getInt();
        if (n < 0 || n > limit) throw new IOException("Invalid dictionary count");
        return n;
    }

    private static List<String> strings(ByteBuffer input) throws IOException {
        int count = count(input, Short.MAX_VALUE);
        List<String> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) values.add(GameWindow.ReadString(input));
        return values;
    }

    private static String indexed(ByteBuffer input, List<String> values) {
        return values.get(values.size() > 127 ? input.getShort() : input.get());
    }

    private static List<Entry> entries(ByteBuffer input, List<String> mods, List<String> modules, Set<Integer> ids, int next)
            throws IOException {
        int count = count(input, next);
        List<Entry> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int id = input.getShort();
            if (id < 0 || id >= next || !ids.add(id)) throw new IOException("Invalid dictionary ID");
            String module = indexed(input, modules), name = GameWindow.ReadString(input);
            int flags = Byte.toUnsignedInt(input.get());
            if ((flags & ~63) != 0) throw new IOException("Unknown dictionary record flags");
            String mod = (flags & 1) == 0 ? "pz-vanilla" : indexed(input, mods);
            if ((flags & 16) != 0) {
                int overrides = (flags & 32) == 0 ? 1 : input.get();
                if (overrides < 0) throw new IOException("Invalid override count");
                for (int j = 0; j < overrides; j++) indexed(input, mods);
            }
            result.add(new Entry(module + "." + name, mod, (flags & 12) != 0, (flags & 2) != 0 || (flags & 1) == 0));
        }
        return result;
    }

    private static String optionalHash(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return "";
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid save mod list");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] bytes = in.readNBytes(MAX_DICTIONARY + 1);
            if (bytes.length > MAX_DICTIONARY) throw new IOException("Save mod list exceeds supported size");
            return hash(bytes);
        }
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static boolean unchanged(Prepared request) throws IOException {
        boolean multiplayer = request.id.startsWith("Multiplayer/");
        Path save = select(request.save.getParent().getParent(), request.id, multiplayer);
        return save.equals(request.save) && request.dictionaryHash.equals(hash(dictionaryBytes(save)))
            && request.modsHash.equals(optionalHash(save.resolve("mods.txt")));
    }

    private static KahluaTable prepare(String id) throws IOException {
        if (job != null || queued != null) return status();
        Prepared request = previewed;
        if (request == null || !request.id.equals(id) || !unchanged(request)) throw new IOException("Preview the current save first");
        Job copy = new Job(request);
        job = copy;
        state = "working";
        Thread worker = new Thread(() -> {
            try {
                copy.backup = backup(request, ZomboidDir.sub("PZO/SaveRepairBackups").toPath());
            } catch (IOException | RuntimeException e) {
                PZOLogger.warn("[WorldSaveRepair] Backup failed: " + e.getMessage());
            } finally {
                copy.done = true;
            }
        }, "PZO Save Repair Backup");
        worker.setDaemon(true);
        worker.start();
        return status();
    }

    static Path backup(Prepared request, Path parent) throws IOException {
        Files.createDirectories(parent);
        String label = request.save.getFileName().toString().replaceAll("[^A-Za-z0-9_.-]", "_");
        if (label.length() > 60) label = label.substring(0, 60);
        Path temp = Files.createTempDirectory(parent, "incomplete-");
        Path source = request.save.toRealPath();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (!dir.toRealPath().equals(dir)) throw new IOException("Linked save directory: " + dir.getFileName());
                Files.createDirectories(temp.resolve(source.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || !file.toRealPath().equals(file)) {
                    throw new IOException("Nonregular save file: " + file.getFileName());
                }
                Files.copy(file, temp.resolve(source.relativize(file)));
                BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (after.size() != attrs.size() || !after.lastModifiedTime().equals(attrs.lastModifiedTime())) {
                    throw new IOException("Save changed during backup: " + file.getFileName());
                }
                return FileVisitResult.CONTINUE;
            }
        });
        if (!unchanged(request) || !request.dictionaryHash.equals(hash(dictionaryBytes(temp)))
            || !request.modsHash.equals(optionalHash(temp.resolve("mods.txt")))) throw new IOException("Save changed during backup");
        Path completed = parent.resolve(label + "-" + BACKUP_TIME.format(LocalDateTime.now()) + "-" + UUID.randomUUID().toString().substring(0, 8));
        return Files.move(temp, completed);
    }

    private static void finishBackup() {
        Job finished = job;
        job = null;
        if (finished.backup == null) {
            state = "backupFailed";
            return;
        }
        queued = finished.request;
        state = "armed";
        PZOLogger.info("[WorldSaveRepair] Backup saved to " + finished.backup);
    }

    private static KahluaTable cancel() {
        if (job == null) {
            queued = null;
            previewed = null;
            state = "idle";
        }
        return status();
    }

    private static KahluaTable status() {
        KahluaTable result = table();
        result.rawset("state", state);
        if (queued != null) result.rawset("save", queued.id);
        if ("applied".equals(state)) {
            result.rawset("visuals", (double) VISUALS_REMOVED.get());
            result.rawset("slots", (double) SLOTS_SKIPPED.get());
        }
        return result;
    }

    public static void beginWorld() {
        if (active != null) finishWorld();
        starting = null;
        if (GameClient.client) return;
        if (GameServer.server) {
            starting = ServerSaveRepair.claimStartup();
            return;
        }
        Prepared request = queued;
        if (request == null) return;
        Path current = Path.of(ZomboidFileSystem.instance.getCurrentSaveDir()).toAbsolutePath().normalize();
        if (!request.save.equals(current)) return;
        queued = null;
        try {
            if (unchanged(request)) {
                starting = request;
                return;
            }
        } catch (IOException | RuntimeException e) {
            PZOLogger.warn("[WorldSaveRepair] Repair canceled: " + e.getMessage());
        }
        state = "changed";
    }

    public static void activate() {
        Prepared request = starting;
        starting = null;
        if (request == null) return;
        if (GameServer.server && !ServerSaveRepair.completeStartup(request)) return;
        VISUALS_REMOVED.set(0);
        SLOTS_SKIPPED.set(0);
        active = request;
        state = "applied";
        String message = "[WorldSaveRepair] Cleaning verified stale clothing references for " + request.id;
        if (GameServer.server) com.pzoptimizer.server.PZOServerLogger.info(message);
        else PZOLogger.info(message);
    }

    public static void finishWorld() {
        if (active == null) return;
        active = null;
        PZOLogger.info("[WorldSaveRepair] Removed " + VISUALS_REMOVED.get() + " stale clothing visuals and skipped "
            + SLOTS_SKIPPED.get() + " unknown modded clothing slots");
    }

    public static void scrubVisuals(ItemVisuals visuals) {
        if (active == null) return;
        visuals.removeIf(visual -> {
            String type = visual.getItemType();
            if (type == null || type.isEmpty()) return false;
            ItemInfo info = WorldDictionary.getItemInfoFromType(type);
            if (info == null || !info.isModded() || info.isExistsAsVanilla() || !info.isRemoved()
                || ScriptManager.instance.getSpecificItem(type) != null) return false;
            VISUALS_REMOVED.incrementAndGet();
            return true;
        });
    }

    public static ItemBodyLocation resolveSlot(String id) {
        ResourceLocation key = ResourceLocation.of(id);
        ItemBodyLocation slot = ItemBodyLocation.get(key);
        if (slot == null && active != null && !"base".equals(key.getNamespace())) SLOTS_SKIPPED.incrementAndGet();
        return slot;
    }

    static boolean patchSaveLoader(ClassNode node) {
        var method = AsmSupport.findMethod(node, "load", "(Ljava/nio/ByteBuffer;IZ)V");
        if (method == null) return false;
        MethodInsnNode parse = null, lookup = null;
        for (var insn : method.instructions) {
            if (!(insn instanceof MethodInsnNode call) || call.getOpcode() != Opcodes.INVOKESTATIC
                || !SLOT.equals(call.owner) || !"get".equals(call.name) || !("(L" + LOCATION + ";)L" + SLOT + ";").equals(call.desc)) continue;
            var prev = call.getPrevious();
            while (prev != null && prev.getOpcode() < 0) prev = prev.getPrevious();
            if (!(prev instanceof MethodInsnNode of) || of.getOpcode() != Opcodes.INVOKESTATIC
                || !LOCATION.equals(of.owner) || !"of".equals(of.name) || !("(Ljava/lang/String;)L" + LOCATION + ";").equals(of.desc)
                || lookup != null) return false;
            parse = of;
            lookup = call;
        }
        if (lookup == null) return false;
        method.instructions.remove(parse);
        method.instructions.set(lookup, new MethodInsnNode(Opcodes.INVOKESTATIC,
            HOOK, "resolveSlot", "(Ljava/lang/String;)L" + SLOT + ";", false));
        return true;
    }

    static boolean patchDictionary(ClassNode node) {
        var method = AsmSupport.findMethod(node, "init", "()V");
        if (method == null) return false;
        if (!beforeReturns(node, "init", "()V", "activate", false)) return false;
        method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "beginWorld", "()V", false));
        return true;
    }

    static boolean patchVisuals(ClassNode node) {
        return beforeReturns(node, "load", "(Ljava/nio/ByteBuffer;I)V", "scrubVisuals", true);
    }

    static boolean patchMainMenu(ClassNode node) {
        var method = AsmSupport.findMethod(node, "enter", "()V");
        if (method == null) return false;
        method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "finishWorld", "()V", false));
        return true;
    }

    private static boolean beforeReturns(ClassNode node, String name, String descriptor, String hook, boolean visual) {
        var method = AsmSupport.findMethod(node, name, descriptor);
        if (method == null) return false;
        boolean patched = false;
        for (var insn : method.instructions.toArray()) {
            if (insn.getOpcode() != Opcodes.RETURN) continue;
            InsnList code = new InsnList();
            if (visual) code.add(new VarInsnNode(Opcodes.ALOAD, 0));
            code.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, hook, visual ? "(L" + VISUALS + ";)V" : "()V", false));
            method.instructions.insertBefore(insn, code);
            patched = true;
        }
        return patched;
    }
}
