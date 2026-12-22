package com.pzoptimizer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import zombie.GameTime;
import zombie.MovingObjectUpdateSchedulerUpdateBucket;
import zombie.SandboxOptions;
import zombie.SoundManager;
import zombie.characters.IsoGameCharacter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.animals.IsoAnimal;
import zombie.core.math.PZMath;
import zombie.debug.DebugType;
import zombie.globalObjects.CGlobalObjects;
import zombie.globalObjects.GlobalObject;
import zombie.globalObjects.GlobalObjectSystem;
import zombie.globalObjects.SGlobalObjects;
import zombie.iso.IsoCell;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoUtils;
import zombie.iso.IsoWorld;
import zombie.iso.objects.IsoDeadBody;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.network.PacketTypes;
import zombie.network.ServerOptions;
import zombie.network.id.IIdentifiable;
import zombie.network.id.ObjectIDType;
import zombie.network.packets.INetworkPacket;
import zombie.scripting.objects.CharacterTrait;
import zombie.vehicles.BaseVehicle;

/**
 * Ahri Game Step 4: read-on-workers, apply-in-order simulation preparation and exact O(1) trims.
 *
 * 1. Crowd separation edge pre-warm (prewarmCrowdEdges): precomputes IsoGridSquare.isBlockedTo
 *    across FrameWorkers and populates CrowdEdgeMemo on the game thread before stock separate().
 * 2. Zombie vocal scan (updateZombieVocals): evaluates listener range across FrameWorkers, then
 *    calls each zombie's original updateVocalProperties() in exact zombieList order.
 * 3. Near-vehicle fast filter (getNearVehicleFast): skips 9-16 chunk lookups when no vehicle is
 *    near and falls back to stock chunk-order scan whenever >= 2 vehicles match.
 * 4. Farming plant fast lookup (getFarmingPlantFast): caches the farming GlobalObjectSystem by
 *    registry index, verifies its identity, and returns null in O(1) when zero crops exist.
 * 5. Animal vocal list index (updateAnimalVocals): caches the ordered IsoAnimal subset of
 *    IsoCell.objectList keyed on HashSet.modCount so ProcessObjects avoids scanning zombies.
 * 6. Dead-body rot/removal filter (updateDeadBodies): scans human corpses read-only across
 *    FrameWorkers and runs exact stock updates in order only for corpses needing a transition.
 */
public final class AhriSimPrep {
    public static final Object FALLBACK = new Object();

    private static final int CROWD_SQUARE_THRESHOLD = 16;
    private static final int VOCAL_ZOMBIE_THRESHOLD = 64;
    private static final int BODY_PARALLEL_THRESHOLD = 64;
    private static final int VEHICLE_DIRECT_SCAN_LIMIT = 64;
    private static final float VOCAL_RANGE_SQ = 70.0F * 70.0F;
    private static final Set<String> VOCAL_METHOD = Set.of("updateVocalProperties");
    private static final Set<String> RANGE_METHOD = Set.of("isListenerInRange");

    private static volatile boolean crowdFailed;
    private static volatile boolean vocalFailed;
    private static volatile boolean bodyFailed;
    private static volatile boolean animalFailed;
    private static boolean crowdAnnounced;
    private static boolean vocalAnnounced;
    private static boolean bodyAnnounced;

    // Reusable game-thread scratch buffers (cleared after each pass so no game objects are retained)
    private static IsoGridSquare[] edgeFrom = new IsoGridSquare[256];
    private static IsoGridSquare[] edgeTo = new IsoGridSquare[256];
    private static boolean[] edgeResult = new boolean[256];
    private static IsoGridSquare[] seenTable = new IsoGridSquare[512];
    private static boolean[] vocalRange = new boolean[256];
    private static float[] vocalX = new float[256], vocalY = new float[256];
    private static Thread vocalApplyThread;
    private static int vocalIndex = -1;
    private static final float[] listenerX = new float[4];
    private static final float[] listenerY = new float[4];

    // Farming GlobalObjectSystem cache (game thread only)
    private static GlobalObjectSystem cachedFarmingSys;
    private static int cachedFarmingSysCount = -1;
    private static int cachedFarmingIndex = -1;
    private static boolean cachedFarmingClient;

    // Ordered IsoAnimal cache keyed on IsoCell.objectList HashSet.modCount (game thread only)
    private static Set<IsoMovingObject> cachedAnimalSource;
    private static int cachedAnimalModCount = Integer.MIN_VALUE;
    private static final ArrayList<IsoAnimal> cachedAnimals = new ArrayList<>();

    // Dead-body parallel scan scratch (game thread only, cleared after each pass)
    private static IsoDeadBody[] bodySnap = new IsoDeadBody[256];
    private static byte[] bodyFlags = new byte[256];
    private static volatile int bodyHandlesState;
    private static MethodHandle mhBodyWasZombie;
    private static MethodHandle mhBodyRotStageAtDeath;
    private static MethodHandle mhBodyUpdateFakeDead;
    private static MethodHandle mhBodyUpdateRotting;

    static volatile long crowdEdgesPrewarmed, crowdParallelBatches;
    static volatile long vocalsScanned, vocalParallelBatches;
    static volatile long nearVehicleFastHits, nearVehicleFallbacks;
    static volatile long farmingFastNulls, farmingFastLookups;
    static volatile long animalCacheHits, animalCacheRebuilds;
    static volatile long bodiesScanned, bodiesSkipped, bodyParallelBatches;

    private AhriSimPrep() {}

    static void clearCaches() {
        cachedFarmingSys = null;
        cachedFarmingSysCount = -1;
        cachedFarmingIndex = -1;
        cachedAnimalSource = null;
        cachedAnimalModCount = Integer.MIN_VALUE;
        cachedAnimals.clear();
    }

    /**
     * Called at the entry of MovingObjectUpdateSchedulerUpdateBucket.update(int frameCounter).
     * Purely warms CrowdEdgeMemo for occupied squares in this bucket; never alters update order or game state.
     */
    public static void prewarmCrowdEdges(MovingObjectUpdateSchedulerUpdateBucket bucket, int frameCounter) {
        if (crowdFailed || !AhriGame.on() || !CrowdEdgeMemo.canPrewarm()) return;
        int workers = FrameWorkers.workerCount();
        if (workers <= 0) return;
        try {
            List<IsoMovingObject> list = bucket.getBucket(frameCounter);
            if (list == null || list.size() < 24) return;
            long key = CrowdEdgeMemo.currentKey();

            // Gather unique (current, neighbor) pairs not yet in CrowdEdgeMemo for this tick/epoch
            int uniqueSquares = 0;
            int pairCount = 0;
            int mask = seenTable.length - 1;
            int seenCount = 0;
            for (int i = 0, n = list.size(); i < n; i++) {
                IsoMovingObject obj = list.get(i);
                if (obj == null) continue;
                IsoGridSquare sq = obj.getCurrentSquare();
                if (sq == null) continue;

                // Open-addressing identity dedup of occupied squares
                if (seenCount * 2 >= seenTable.length) {
                    growSeenTable();
                    mask = seenTable.length - 1;
                }
                int slot = (System.identityHashCode(sq) * 0x9E3779B9) & mask;
                boolean duplicate = false;
                while (true) {
                    IsoGridSquare existing = seenTable[slot];
                    if (existing == null) {
                        seenTable[slot] = sq;
                        seenCount++;
                        break;
                    }
                    if (existing == sq) {
                        duplicate = true;
                        break;
                    }
                    slot = (slot + 1) & mask;
                }
                if (duplicate) continue;

                IsoGridSquare[] around = sq.getSurroundingSquares();
                if (around == null) continue;
                int before = pairCount;
                for (int d = 0; d < 8 && d < around.length; d++) {
                    IsoGridSquare nb = around[d];
                    if (nb == null || nb == sq || nb.getMovingObjects().isEmpty()) continue;
                    if (CrowdEdgeMemo.hasEntry(sq, nb, key)) continue;
                    if (pairCount == edgeFrom.length) growEdgeBuffers();
                    edgeFrom[pairCount] = sq;
                    edgeTo[pairCount] = nb;
                    pairCount++;
                }
                if (pairCount > before) uniqueSquares++;
            }
            Arrays.fill(seenTable, null);

            if (uniqueSquares < CROWD_SQUARE_THRESHOLD || pairCount < CROWD_SQUARE_THRESHOLD * 2) {
                Arrays.fill(edgeFrom, 0, pairCount, null);
                Arrays.fill(edgeTo, 0, pairCount, null);
                return;
            }

            final IsoGridSquare[] fromArr = edgeFrom;
            final IsoGridSquare[] toArr = edgeTo;
            final boolean[] outArr = edgeResult;
            final int total = pairCount;
            int chunks = Math.min(workers + 1, (total + 31) / 32);
            int stride = (total + chunks - 1) / chunks;
            try {
                Throwable problem = FrameWorkers.run(chunks, chunk -> {
                    int start = chunk * stride;
                    int end = Math.min(total, start + stride);
                    for (int k = start; k < end; k++) {
                        outArr[k] = fromArr[k].isBlockedTo(toArr[k]);
                    }
                });
                if (problem != null) {
                    crowdFailed = true;
                    PZOLogger.warn("[Ahri] Crowd edge pre-warm off for this session: " + problem);
                    return;
                }
                // Ordered apply on the game thread only if epoch has not moved
                if (CrowdEdgeMemo.currentKey() == key) {
                    for (int k = 0; k < total; k++) {
                        CrowdEdgeMemo.store(fromArr[k], toArr[k], key, outArr[k]);
                    }
                    crowdEdgesPrewarmed += total;
                    crowdParallelBatches++;
                    if (!crowdAnnounced) {
                        crowdAnnounced = true;
                        PZOLogger.info("[Ahri] Pre-warming crowd separation edges on frame workers");
                    }
                }
            } finally {
                Arrays.fill(fromArr, 0, total, null);
                Arrays.fill(toArr, 0, total, null);
            }
        } catch (Throwable t) {
            Arrays.fill(seenTable, null);
            crowdFailed = true;
            PZOLogger.warn("[Ahri] Crowd edge pre-warm off for this session: " + t);
        }
    }

    /**
     * Replaces IsoCell.updateZombieVocals(). Returns true when handled, false to run stock.
     */
    public static boolean updateZombieVocals(IsoCell cell) {
        if (vocalFailed || !AhriGame.on() || vocalApplyThread != null || GameServer.server
                || !AhriSimPrepPatch.rangeHooked) return false;
        if (SoundManager.instance == null || SoundManager.instance.getClass() != SoundManager.class) return false;
        if (ZombieBuddyCompat.conflict("zombie/characters/IsoZombie", VOCAL_METHOD, "Ahri zombie vocal scan") != null
                || ZombieBuddyCompat.conflict(AhriSimPrepPatch.SOUND, RANGE_METHOD, "Ahri zombie vocal range") != null) return false;
        ArrayList<IsoZombie> zombies = cell.getZombieList();
        int size = zombies.size();
        int workers = FrameWorkers.workerCount();
        if (size < VOCAL_ZOMBIE_THRESHOLD || workers <= 0) return false;
        try {
            int listeners = 0;
            int numPlayers = Math.min(IsoPlayer.numPlayers, listenerX.length);
            for (int p = 0; p < numPlayers; p++) {
                IsoPlayer player = IsoPlayer.players[p];
                if (player != null && !player.hasTrait(CharacterTrait.DEAF)) {
                    listenerX[listeners] = player.getX();
                    listenerY[listeners] = player.getY();
                    listeners++;
                }
            }

            if (vocalRange.length < size) {
                int capacity = Math.max(size, vocalRange.length * 2);
                vocalRange = new boolean[capacity];
                vocalX = new float[capacity];
                vocalY = new float[capacity];
            }
            final int listenerCount = listeners;
            int chunks = Math.min(workers + 1, (size + 63) / 64);
            int stride = (size + chunks - 1) / chunks;
            Throwable problem = FrameWorkers.run(chunks, chunk -> {
                int start = chunk * stride;
                int end = Math.min(size, start + stride);
                scanVocalsRange(zombies, start, end, listenerCount);
            });
            if (problem != null) {
                vocalFailed = true;
                PZOLogger.warn("[Ahri] Parallel zombie vocal scan off for this session: " + problem);
                return false;
            }
            vocalParallelBatches++;
        } catch (Throwable t) {
            vocalFailed = true;
            PZOLogger.warn("[Ahri] Parallel zombie vocal scan off for this session: " + t);
            return false;
        }

        // Preserve the original vocal method, including advice, overrides and all audio side effects.
        vocalApplyThread = Thread.currentThread();
        try {
            for (int i = 0; i < zombies.size(); i++) {
                vocalIndex = i < size ? i : -1;
                zombies.get(i).updateVocalProperties();
            }
        } finally {
            vocalIndex = -1;
            vocalApplyThread = null;
        }
        vocalsScanned += size;
        if (!vocalAnnounced) {
            vocalAnnounced = true;
            PZOLogger.info("[Ahri] Scanning zombie vocal range on frame workers with ordered stock calls");
        }
        return true;
    }

    public static int cachedListenerRange(float x, float y, float range) {
        int i = vocalIndex;
        if (i < 0 || Thread.currentThread() != vocalApplyThread || range != 70f
                || x != vocalX[i] || y != vocalY[i]) return -1;
        return vocalRange[i] ? 1 : 0;
    }

    private static void scanVocalsRange(ArrayList<IsoZombie> zombies, int from, int to, int listenerCount) {
        for (int i = from; i < to; i++) {
            IsoZombie z = zombies.get(i);
            float zx = vocalX[i] = z.getX();
            float zy = vocalY[i] = z.getY();
            boolean inRange = false;
            for (int p = 0; p < listenerCount; p++) {
                if (IsoUtils.DistanceToSquared(listenerX[p], listenerY[p], zx, zy) < VOCAL_RANGE_SQ) {
                    inRange = true;
                    break;
                }
            }
            vocalRange[i] = inRange;
        }
    }

    /**
     * Exact fast path for IsoGameCharacter.getNearVehicle().
     * Returns null (no near vehicle), a unique matching BaseVehicle, or FALLBACK to run stock chunk scan.
     */
    public static Object getNearVehicleFast(IsoGameCharacter ch) {
        if (!AhriGame.on() || GameServer.server) return FALLBACK;
        if (ch.getVehicle() != null) {
            nearVehicleFastHits++;
            return null;
        }
        IsoWorld world = IsoWorld.instance;
        IsoCell cell = world != null ? world.currentCell : null;
        if (cell == null) return FALLBACK;
        Set<BaseVehicle> vehicles = cell.getVehicles();
        if (vehicles == null) return FALLBACK;
        int n = vehicles.size();
        if (n == 0) {
            nearVehicleFastHits++;
            return null;
        }
        if (n > VEHICLE_DIRECT_SCAN_LIMIT) {
            nearVehicleFallbacks++;
            return FALLBACK;
        }

        int cz = PZMath.fastfloor(ch.getZ());
        boolean localPlayer = (ch instanceof IsoPlayer p && p.isLocalPlayer());
        int playerIdx = localPlayer ? ((IsoPlayer) ch).playerIndex : -1;

        BaseVehicle match = null;
        for (BaseVehicle v : vehicles) {
            if (v == null || v.getScript() == null) continue;
            if (PZMath.fastfloor(v.getZ()) != cz) continue;
            if (localPlayer && v.getTargetAlpha(playerIdx) == 0.0F) continue;
            if (ch.DistToSquared(v) >= 16.0F) continue;
            if (v.chunk == null || !v.chunk.vehicles.contains(v)) {
                nearVehicleFallbacks++;
                return FALLBACK;
            }
            if (match != null) {
                // Multiple vehicles within 4 tiles: let stock chunk-order loop pick the exact first one.
                nearVehicleFallbacks++;
                return FALLBACK;
            }
            match = v;
        }
        nearVehicleFastHits++;
        return match;
    }

    /**
     * Exact fast path for IsoGridSquare.getFarmingPlant().
     * Caches the farming GlobalObjectSystem at its registry index and skips lookup when count == 0.
     */
    public static Object getFarmingPlantFast(IsoGridSquare square) {
        if (!AhriGame.on()) return FALLBACK;
        try {
            boolean isClient = GameClient.client;
            int sysCount = isClient ? CGlobalObjects.getSystemCount() : SGlobalObjects.getSystemCount();
            GlobalObjectSystem sys = cachedFarmingSys;
            boolean registered = sys != null && cachedFarmingIndex >= 0 && cachedFarmingIndex < sysCount
                && (isClient ? CGlobalObjects.getSystemByIndex(cachedFarmingIndex) : SGlobalObjects.getSystemByIndex(cachedFarmingIndex)) == sys;
            if (sysCount != cachedFarmingSysCount || isClient != cachedFarmingClient || (sysCount > 0 && !registered)) {
                sys = sysCount == 0 ? null
                    : isClient ? CGlobalObjects.getSystemByName("farming") : SGlobalObjects.getSystemByName("farming");
                cachedFarmingSys = sys;
                cachedFarmingSysCount = sysCount;
                cachedFarmingClient = isClient;
                cachedFarmingIndex = -1;
                if (sys != null) {
                    for (int i = 0; i < sysCount; i++) {
                        if ((isClient ? CGlobalObjects.getSystemByIndex(i) : SGlobalObjects.getSystemByIndex(i)) == sys) {
                            cachedFarmingIndex = i;
                            break;
                        }
                    }
                }
            }
            if (sys == null || sys.getObjectCount() == 0) {
                farmingFastNulls++;
                return null;
            }
            farmingFastLookups++;
            return sys.getObjectAt(square);
        } catch (Throwable ignored) {
            return FALLBACK;
        }
    }

    /**
     * Replaces the animal vocal scan loop inside IsoCell.ProcessObjects(Iterator).
     * Caches the ordered IsoAnimal subset of objectList keyed on HashSet.modCount.
     */
    public static void updateAnimalVocals(IsoCell cell) {
        Set<IsoMovingObject> objects = cell.getObjectList();
        if (objects == null || objects.isEmpty()) return;

        if (!animalFailed && AhriGame.on()) {
            boolean prepared = false;
            try {
                int mod = AnimalLosIndex.hashSetModCount(objects);
                if (mod != Integer.MIN_VALUE) {
                    if (cachedAnimalSource != objects || cachedAnimalModCount != mod) {
                        cachedAnimals.clear();
                        for (IsoMovingObject obj : objects) {
                            if (obj instanceof IsoAnimal animal) {
                                cachedAnimals.add(animal);
                            }
                        }
                        cachedAnimalSource = objects;
                        cachedAnimalModCount = mod;
                        animalCacheRebuilds++;
                    } else {
                        animalCacheHits++;
                    }
                    prepared = true;
                }
            } catch (Throwable t) {
                animalFailed = true;
                cachedAnimalSource = null;
                cachedAnimals.clear();
                PZOLogger.warn("[Ahri] Animal vocal index off for this session: " + t);
            }
            if (prepared) {
                try {
                    for (int i = 0, n = cachedAnimals.size(); i < n; i++) {
                        IsoAnimal animal = cachedAnimals.get(i);
                        if (!animal.isOnHook()) {
                            animal.updateVocalProperties();
                            animal.updateLoopingSounds();
                        }
                    }
                    return;
                } catch (RuntimeException | Error t) {
                    animalFailed = true;
                    cachedAnimalSource = null;
                    cachedAnimals.clear();
                    PZOLogger.warn("[Ahri] Animal vocal index off after apply failure: " + t);
                    throw t;
                }
            }
        }

        // Exact stock fallback
        for (IsoMovingObject obj : objects) {
            if (obj instanceof IsoAnimal animal && !animal.isOnHook()) {
                animal.updateVocalProperties();
                animal.updateLoopingSounds();
            }
        }
    }

    private static boolean ensureBodyHandles() {
        int s = bodyHandlesState;
        if (s != 0) return s > 0;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(IsoDeadBody.class, MethodHandles.lookup());
            var fWasZombie = IsoDeadBody.class.getDeclaredField("wasZombie");
            fWasZombie.setAccessible(true);
            mhBodyWasZombie = lookup.unreflectGetter(fWasZombie)
                    .asType(MethodType.methodType(boolean.class, IsoDeadBody.class));

            var fRotAtDeath = IsoDeadBody.class.getDeclaredField("zombieRotStageAtDeath");
            fRotAtDeath.setAccessible(true);
            mhBodyRotStageAtDeath = lookup.unreflectGetter(fRotAtDeath)
                    .asType(MethodType.methodType(int.class, IsoDeadBody.class));

            mhBodyUpdateFakeDead = lookup.findSpecial(
                    IsoDeadBody.class, "updateFakeDead", MethodType.methodType(boolean.class), IsoDeadBody.class);
            mhBodyUpdateRotting = lookup.findSpecial(
                    IsoDeadBody.class, "updateRotting", MethodType.methodType(void.class, float.class, float.class), IsoDeadBody.class);

            bodyHandlesState = 1;
            return true;
        } catch (Throwable t) {
            bodyHandlesState = -1;
            PZOLogger.warn("[Ahri] Parallel corpse scan could not bind fields, staying off: " + t);
            return false;
        }
    }

    /**
     * Replaces IsoDeadBody.updateBodies() when >= 64 corpses exist and all are human corpses.
     * Returns true when handled, false to run stock updateBodies().
     */
    public static boolean updateDeadBodies() {
        if (bodyFailed || !AhriGame.on() || GameClient.client) return false;
        int workers = FrameWorkers.workerCount();
        if (workers <= 0 || !ensureBodyHandles()) return false;

        boolean applying = false;
        int copied = 0;
        try {
            float hoursForCorpseRemoval = (float) SandboxOptions.instance.hoursForCorpseRemoval.getValue();
            if (hoursForCorpseRemoval <= 0.0F) return true;

            Collection<IIdentifiable> rawBodies = ObjectIDType.DeadBody.getObjects();
            int size = rawBodies.size();
            if (size < BODY_PARALLEL_THRESHOLD) return false;

            if (bodySnap.length < size) {
                int cap = Math.max(size, bodySnap.length * 2);
                bodySnap = new IsoDeadBody[cap];
                bodyFlags = new byte[cap];
            }

            int count = 0;
            for (IIdentifiable ii : rawBodies) {
                if (!(ii instanceof IsoDeadBody body)) return false;
                if (body.getAnimalVisual() != null) {
                    // Stock mutates hoursPerRotStage from /3 to /4 upon seeing any animal corpse; keep stock exact.
                    Arrays.fill(bodySnap, 0, count, null);
                    return false;
                }
                bodySnap[count++] = body;
                copied = count;
            }
            if (count < BODY_PARALLEL_THRESHOLD) {
                Arrays.fill(bodySnap, 0, count, null);
                return false;
            }

            final float hoursPerRotStage = hoursForCorpseRemoval / 3.0F;
            final float worldAge = (float) GameTime.getInstance().getWorldAgeHours();
            final boolean removePlayerCorpses = ServerOptions.instance.removePlayerCorpsesOnCorpseRemoval.getValue();
            final IsoDeadBody[] bodies = bodySnap;
            final byte[] flags = bodyFlags;
            final int total = count;

            int chunks = Math.min(workers + 1, (total + 63) / 64);
            int stride = (total + chunks - 1) / chunks;
            try {
                Throwable problem = FrameWorkers.run(chunks, chunk -> {
                    int start = chunk * stride;
                    int end = Math.min(total, start + stride);
                    for (int i = start; i < end; i++) {
                        flags[i] = classifyHumanBody(bodies[i], worldAge, hoursForCorpseRemoval, hoursPerRotStage, removePlayerCorpses);
                    }
                });
                if (problem != null) {
                    bodyFailed = true;
                    PZOLogger.warn("[Ahri] Parallel corpse scan off for this session: " + problem);
                    return false;
                }
                bodyParallelBatches++;

                applying = true;
                int skipped = 0;
                for (int i = 0; i < total; i++) {
                    if (flags[i] == 0) {
                        skipped++;
                        continue;
                    }
                    applyHumanBody(bodies[i], worldAge, hoursForCorpseRemoval, hoursPerRotStage, removePlayerCorpses);
                }
                bodiesScanned += total;
                bodiesSkipped += skipped;
                if (!bodyAnnounced) {
                    bodyAnnounced = true;
                    PZOLogger.info("[Ahri] Filtering dead-body rot/removal checks on frame workers");
                }
                return true;
            } finally {
                Arrays.fill(bodies, 0, total, null);
            }
        } catch (Throwable t) {
            bodyFailed = true;
            PZOLogger.warn("[Ahri] Parallel corpse scan off for this session: " + t);
            if (applying) {
                // Stock processing cannot be replayed after a rot transition, random draw or removal has started.
                if (t instanceof Error e) throw e;
                if (t instanceof RuntimeException e) throw e;
                throw new IllegalStateException("Corpse update failed during ordered application", t);
            }
            return false;
        } finally {
            Arrays.fill(bodySnap, 0, copied, null);
        }
    }

    private static byte classifyHumanBody(
            IsoDeadBody body,
            float worldAge,
            float hoursForCorpseRemoval,
            float hoursPerRotStage,
            boolean removePlayerCorpses) {
        var hv = body.getHumanVisual();
        if (hv == null) return 0;
        float deathTime = body.getDeathTime();
        if (deathTime > worldAge) return 1;
        if (body.isFakeDead()) return 1;
        boolean wasZombie;
        int rotAtDeath;
        try {
            wasZombie = (boolean) mhBodyWasZombie.invokeExact(body);
            rotAtDeath = (int) mhBodyRotStageAtDeath.invokeExact(body);
        } catch (Throwable t) {
            return 1;
        }
        if (!removePlayerCorpses && !wasZombie) return 0;

        float age = worldAge - deathTime;
        boolean skel = body.isSkeleton();
        if (!skel) {
            int stages = (int) (age / hoursPerRotStage);
            int newStage = rotAtDeath + stages;
            if (stages < 3) {
                newStage = PZMath.clamp(newStage, 1, 3);
            }
            if ((newStage <= 3 && newStage != hv.zombieRotStage) || stages == 3) {
                return 1;
            }
        }
        if (!(age < hoursForCorpseRemoval + (skel ? hoursPerRotStage : 0.0F))) {
            return 1;
        }
        return 0;
    }

    private static void applyHumanBody(
            IsoDeadBody body,
            float worldAge,
            float hoursForCorpseRemoval,
            float hoursPerRotStage,
            boolean removePlayerCorpses) throws Throwable {
        var hv = body.getHumanVisual();
        if (hv == null) return;
        if (body.getDeathTime() > worldAge) {
            body.setDeathTime(worldAge);
            hv.zombieRotStage = (int) mhBodyRotStageAtDeath.invokeExact(body);
        }
        boolean wasZombie = (boolean) mhBodyWasZombie.invokeExact(body);
        if (!(boolean) mhBodyUpdateFakeDead.invokeExact(body) && (removePlayerCorpses || wasZombie)) {
            int stageOld = hv.zombieRotStage;
            mhBodyUpdateRotting.invokeExact(body, worldAge, hoursPerRotStage);
            int stageNew = hv.zombieRotStage;
            float age = worldAge - body.getDeathTime();
            if (!(age < hoursForCorpseRemoval + (body.isSkeleton() ? hoursPerRotStage : 0.0F))) {
                int stages = (int) (age / hoursPerRotStage);
                DebugType.Death.noise("%s REMOVE %d -> %d age=%.2f stages=%d", body, stageOld, stageNew, age, stages);
                if (GameServer.server) {
                    INetworkPacket.sendToAll(PacketTypes.PacketType.RemoveCorpseFromMap, body);
                }
                body.removeFromWorld();
                body.removeFromSquare();
            }
        }
    }

    private static void growSeenTable() {
        IsoGridSquare[] old = seenTable;
        IsoGridSquare[] next = new IsoGridSquare[old.length * 2];
        int mask = next.length - 1;
        for (IsoGridSquare sq : old) {
            if (sq == null) continue;
            int slot = (System.identityHashCode(sq) * 0x9E3779B9) & mask;
            while (next[slot] != null) slot = (slot + 1) & mask;
            next[slot] = sq;
        }
        seenTable = next;
    }

    private static void growEdgeBuffers() {
        int next = edgeFrom.length * 2;
        edgeFrom = Arrays.copyOf(edgeFrom, next);
        edgeTo = Arrays.copyOf(edgeTo, next);
        edgeResult = Arrays.copyOf(edgeResult, next);
    }

    static String diagnosticJson() {
        return "{\"crowd_edges\": " + crowdEdgesPrewarmed + ", \"crowd_batches\": " + crowdParallelBatches
            + ", \"crowd_failed\": " + crowdFailed
            + ", \"vocals_scanned\": " + vocalsScanned + ", \"vocal_batches\": " + vocalParallelBatches
            + ", \"vocal_failed\": " + vocalFailed
            + ", \"near_vehicle_fast\": " + nearVehicleFastHits + ", \"near_vehicle_fallback\": " + nearVehicleFallbacks
            + ", \"farming_fast_nulls\": " + farmingFastNulls + ", \"farming_fast_lookups\": " + farmingFastLookups
            + ", \"animal_cache_hits\": " + animalCacheHits + ", \"animal_cache_rebuilds\": " + animalCacheRebuilds
            + ", \"bodies_scanned\": " + bodiesScanned + ", \"bodies_skipped\": " + bodiesSkipped
            + ", \"body_batches\": " + bodyParallelBatches + "}";
    }
}
