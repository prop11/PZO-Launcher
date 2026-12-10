package com.pzoptimizer;

import com.pzoptimizer.server.PZOServerLogger;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnList;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import com.pzoptimizer.shaded.asm.tree.JumpInsnNode;
import com.pzoptimizer.shaded.asm.tree.LabelNode;
import com.pzoptimizer.shaded.asm.tree.MethodInsnNode;
import com.pzoptimizer.shaded.asm.tree.VarInsnNode;
import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import zombie.ZomboidFileSystem;
import zombie.core.raknet.UdpConnection;
import zombie.network.GameServer;

public final class ServerSaveRepair {
    private static final String HOOK = "com/pzoptimizer/ServerSaveRepair";
    private static final String COMMAND = "pzorepair";
    private static final String USAGE = "Usage: pzorepair preview | queue | status | cancel";
    private static volatile boolean installed;
    private static WorldSaveRepair.Prepared startup;

    private ServerSaveRepair() {}

    public static void install(Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(ClassLoader loader, String name, Class<?> type, ProtectionDomain domain, byte[] bytes) {
                if (name == null || bytes == null) return null;
                AsmSupport.NodeTransform patch = patchFor(name);
                return patch == null ? null : AsmSupport.transform(bytes, loader, "dedicated save repair " + name, patch);
            }
        }, instrumentation.isRetransformClassesSupported());
        installed = true;
        if (!instrumentation.isRetransformClassesSupported()) return;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (patchFor(loaded.getName().replace('.', '/')) == null || !instrumentation.isModifiableClass(loaded)) continue;
            try {
                instrumentation.retransformClasses(loaded);
            } catch (Exception | LinkageError e) {
                PZOServerLogger.warn("Could not install save repair for " + loaded.getName() + ": " + e);
            }
        }
    }

    static boolean installed() {
        return installed;
    }

    private static AsmSupport.NodeTransform patchFor(String name) {
        return switch (name) {
            case "zombie/network/GameServer" -> ServerSaveRepair::patchServer;
            case "zombie/world/WorldDictionary" -> WorldSaveRepair::patchDictionary;
            case "zombie/core/skinnedmodel/visual/ItemVisuals" -> WorldSaveRepair::patchVisuals;
            case "zombie/iso/objects/IsoDeadBody", "zombie/characters/IsoPlayer" -> WorldSaveRepair::patchSaveLoader;
            default -> null;
        };
    }

    private record Target(Path cache, Path saves, String name) {
        String id() { return "Multiplayer/" + name; }
        Path marker() { return cache.resolve("PZO/SaveRepairQueue").resolve(name + ".request"); }
        Path save() throws IOException { return WorldSaveRepair.select(saves, id(), true); }
    }

    private static Target target() throws IOException {
        var fs = ZomboidFileSystem.instance;
        String name = GameServer.serverName;
        if (name == null || name.isBlank() || name.equals(".") || name.equals("..")
            || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0) {
            throw new IOException("Invalid server name");
        }
        return new Target(Path.of(fs.getCacheDir()).toAbsolutePath().normalize(),
            Path.of(fs.getSaveDir()).toAbsolutePath().normalize(), name);
    }

    private static boolean dedicated() {
        return GameServer.server && !GameServer.coop;
    }

    private static boolean pending(Path marker) throws IOException {
        if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unable to read repair request");
        return true;
    }

    public static synchronized String command(String input, UdpConnection connection) {
        if (input == null) return null;
        String[] args = input.strip().split("\\s+", 2);
        if (!COMMAND.equalsIgnoreCase(args[0])) return null;
        if (connection != null || !dedicated()) return "pzorepair is available from the dedicated server console or RCON.";
        if (args.length != 2) return USAGE;
        try {
            Target target = target();
            Path marker = target.marker();
            return switch (args[1].toLowerCase(java.util.Locale.ROOT)) {
                case "preview" -> {
                    var mods = ModLists.serverMods(target.cache.resolve("Server").resolve(target.name + ".ini").toFile());
                    yield target.id() + ": " + WorldSaveRepair.serverPreview(target.save(), mods)
                        + (mods == null ? " Preview uses existing dictionary removal flags." : " Preview uses the Mods= list on disk.");
                }
                case "queue" -> {
                    WorldSaveRepair.serverSnapshot(target.save(), target.id());
                    if (pending(marker)) yield "Repair is already queued for " + target.id() + ".";
                    Files.createDirectories(marker.getParent());
                    Files.createFile(marker);
                    yield "Repair queued for " + target.id() + ". Stop the server cleanly and restart. PZO will back up the save before repairing it.";
                }
                case "status" -> pending(marker) ? "Repair queued for " + target.id() + "."
                    : "No repair queued for " + target.id() + ". Check the startup log for any completed backup.";
                case "cancel" -> {
                    if (!pending(marker)) yield "No repair queued for " + target.id() + ".";
                    Files.delete(marker);
                    yield "Canceled queued repair for " + target.id() + ".";
                }
                default -> USAGE;
            };
        } catch (IOException | RuntimeException e) {
            PZOServerLogger.warn("[WorldSaveRepair] " + e.getMessage());
            return "Save repair request failed. Check the server log.";
        }
    }

    public static void prepareStartup() {
        if (!dedicated()) return;
        startup = null;
        try {
            Target target = target();
            if (!pending(target.marker())) return;
            var snapshot = WorldSaveRepair.serverSnapshot(target.save(), target.id());
            PZOServerLogger.info("[WorldSaveRepair] Backing up " + target.id() + " before loading the world.");
            Path backup = WorldSaveRepair.backup(snapshot, target.cache.resolve("PZO/SaveRepairBackups"));
            PZOServerLogger.info("[WorldSaveRepair] Backup saved to " + backup);
            startup = snapshot;
        } catch (IOException | RuntimeException e) {
            PZOServerLogger.warn("[WorldSaveRepair] Startup backup failed. Repair stays queued: " + e.getMessage());
        }
    }

    static WorldSaveRepair.Prepared claimStartup() {
        var snapshot = startup;
        startup = null;
        if (snapshot == null || !dedicated()) return null;
        try {
            Path current = Path.of(ZomboidFileSystem.instance.getCurrentSaveDir()).toAbsolutePath().normalize();
            if (snapshot.save().equals(current) && WorldSaveRepair.unchanged(snapshot)) {
                if (pending(target().marker())) return snapshot;
            } else {
                PZOServerLogger.warn("[WorldSaveRepair] World changed after backup. Repair stays queued.");
            }
        } catch (IOException | RuntimeException e) {
            PZOServerLogger.warn("[WorldSaveRepair] Could not claim queued repair: " + e.getMessage());
        }
        return null;
    }

    static boolean completeStartup(WorldSaveRepair.Prepared snapshot) {
        try {
            Target target = target();
            return snapshot.id().equals(target.id()) && Files.deleteIfExists(target.marker());
        } catch (IOException | RuntimeException e) {
            PZOServerLogger.warn("[WorldSaveRepair] Could not consume queued repair: " + e.getMessage());
            return false;
        }
    }

    static boolean patchServer(ClassNode node) {
        String descriptor = "(Ljava/lang/String;Lzombie/core/raknet/UdpConnection;)Ljava/lang/String;";
        var handler = AsmSupport.findMethod(node, "handleServerCommand", descriptor);
        var main = AsmSupport.findMethod(node, "main", "([Ljava/lang/String;)V");
        if (handler == null || main == null) return false;
        MethodInsnNode load = null;
        for (var insn : main.instructions) {
            if (insn instanceof MethodInsnNode call && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                && call.owner.equals("zombie/iso/IsoWorld") && call.name.equals("init") && call.desc.equals("()V")) {
                if (load != null) return false;
                load = call;
            }
        }
        if (load == null) return false;
        main.instructions.insertBefore(load, new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "prepareStartup", "()V", false));

        var stock = new LabelNode();
        var prefix = new InsnList();
        prefix.add(new VarInsnNode(Opcodes.ALOAD, 0));
        prefix.add(new VarInsnNode(Opcodes.ALOAD, 1));
        prefix.add(new MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "command", descriptor, false));
        prefix.add(new InsnNode(Opcodes.DUP));
        prefix.add(new JumpInsnNode(Opcodes.IFNULL, stock));
        prefix.add(new InsnNode(Opcodes.ARETURN));
        prefix.add(stock);
        prefix.add(new InsnNode(Opcodes.POP));
        handler.instructions.insert(prefix);
        return true;
    }
}
