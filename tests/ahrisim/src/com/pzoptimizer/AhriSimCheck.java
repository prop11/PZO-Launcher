package com.pzoptimizer;

import com.pzoptimizer.shaded.asm.ClassReader;
import com.pzoptimizer.shaded.asm.ClassWriter;
import com.pzoptimizer.shaded.asm.Opcodes;
import com.pzoptimizer.shaded.asm.tree.ClassNode;
import com.pzoptimizer.shaded.asm.tree.InsnNode;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.jar.JarFile;
import sun.misc.Unsafe;
import zombie.MovingObjectUpdateSchedulerUpdateBucket;
import zombie.SoundManager;
import zombie.UpdateSchedulerSimulationLevel;
import zombie.audio.BaseSoundEmitter;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.characters.ZombieVocalsManager;
import zombie.core.properties.PropertyContainer;
import zombie.iso.IsoCamera;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunk;
import zombie.iso.IsoChunkLevel;
import zombie.iso.IsoChunkMap;
import zombie.iso.IsoGridSquare;
import zombie.iso.IsoMovingObject;
import zombie.iso.IsoWorld;
import zombie.iso.fboRenderChunk.FBORenderCutaways;
import zombie.iso.SpriteDetails.IsoFlagType;
import zombie.iso.objects.RainManager;
import zombie.network.GameServer;
import zombie.scripting.objects.CharacterTrait;

/**
 * Offline parity verification for Ahri Game Steps 3.5/3.6/4:
 * 1. RainSplashGovernor (IsoChunkLevel updateRainSplashes exterior filter & renderRainSplashes fast path)
 * 2. AhriPreDrawChecksPatch (FBORenderCell checkTreeTranslucency pin, stacking, rejection)
 * 3. AhriSimPrep crowd edge pre-warm (FrameWorkers -> CrowdEdgeMemo vs stock isBlockedTo)
 * 4. AhriSimPrep zombie vocal scan (FrameWorkers read + ordered game-thread apply vs stock updateZombieVocals)
 */
public final class AhriSimCheck {
    private static final Unsafe UNSAFE = unsafe();

    public static void main(String[] args) {
        try {
            String jarPath = args[0];
            require(AhriGame.on(), "AhriGame.on() must be true under -Dpzo.ahriGame=true");
            checkHooks(jarPath);
            checkRainSplashes();
            checkCrowdEdgePrewarm();
            checkZombieVocals();
            checkNearVehicleParity();
            checkFarmingPlantParity();
            checkAnimalVocalsParity();
            checkDeadBodiesParity();
            System.out.println("PASS: RainSplashGovernor, AhriPreDrawChecksPatch, and all AhriSimPrep passes (crowd, vocals, nearVehicle, farming, animals, deadBodies) match stock");
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void checkHooks(String jarPath) throws Exception {
        ClassLoader loader = AhriSimCheck.class.getClassLoader();

        // 1. IsoChunkLevel (RainSplashGovernor)
        byte[] chunkLevelStock = readClass(jarPath, "zombie/iso/IsoChunkLevel");
        byte[] chunkLevelPatched = AsmSupport.transform(chunkLevelStock, loader, "rain splashes", RainSplashGovernor::patchChunkLevel);
        require(chunkLevelPatched != null, "RainSplashGovernor failed to patch IsoChunkLevel");
        verifyBytecode("zombie/iso/IsoChunkLevel", chunkLevelPatched);

        // 2. FBORenderCell (AhriPreDrawChecksPatch standalone + stacked with ChunkTextureKeep + pin rejection)
        byte[] cellRenderStock = readClass(jarPath, AhriPreDrawChecksPatch.RENDER_CELL);
        byte[] preStandalone = AhriPreDrawChecksPatch.transform(cellRenderStock, null, loader);
        require(preStandalone != null, "AhriPreDrawChecksPatch refused supported FBORenderCell");
        verifyBytecode(AhriPreDrawChecksPatch.RENDER_CELL, preStandalone);

        byte[] keep = AsmSupport.transform(cellRenderStock, loader, "chunk texture keep", ChunkTextureKeep::patchRenderCell);
        require(keep != null, "ChunkTextureKeep failed to patch FBORenderCell");
        byte[] preStacked = AhriPreDrawChecksPatch.transform(cellRenderStock, keep, loader);
        require(preStacked != null, "AhriPreDrawChecksPatch refused stacked FBORenderCell");
        verifyBytecode(AhriPreDrawChecksPatch.RENDER_CELL, preStacked);

        require(AhriPreDrawChecksPatch.transform(injectNop(cellRenderStock, "checkTreeTranslucency",
            "(ILzombie/iso/fboRenderChunk/FBORenderLevels;)Z"), null, loader) == null,
            "modified checkTreeTranslucency was accepted");
        require(AhriPreDrawChecksPatch.transform(injectNop(cellRenderStock, "isTreeRenderedEveryFrame",
            "(Lzombie/iso/IsoObject;)Z"), null, loader) == null,
            "modified isTreeRenderedEveryFrame was accepted");

        // 3. MovingObjectUpdateSchedulerUpdateBucket (AhriSimPrepPatch standalone + stacked with ActionParallel + pin rejection)
        byte[] bucketStock = readClass(jarPath, AhriSimPrepPatch.BUCKET);
        byte[] bucketStandalone = AhriSimPrepPatch.transformBucket(bucketStock, null, loader);
        require(bucketStandalone != null, "AhriSimPrepPatch refused supported bucket");
        verifyBytecode(AhriSimPrepPatch.BUCKET, bucketStandalone);

        byte[] bucketAction = AsmSupport.transform(bucketStock, loader, "action bucket", ActionParallel::patchBucket);
        byte[] bucketStacked = AhriSimPrepPatch.transformBucket(bucketStock, bucketAction, loader);
        require(bucketStacked != null, "AhriSimPrepPatch refused stacked bucket");
        verifyBytecode(AhriSimPrepPatch.BUCKET, bucketStacked);

        require(AhriSimPrepPatch.transformBucket(injectNop(bucketStock, "update", "(I)V"), null, loader) == null,
            "modified bucket update was accepted");

        // 4. IsoCell (AhriSimPrepPatch standalone + stacked with LiveProfiler + pin rejection)
        byte[] cellStock = readClass(jarPath, AhriSimPrepPatch.CELL);
        byte[] cellStandalone = AhriSimPrepPatch.transformCell(cellStock, null, loader);
        require(cellStandalone != null, "AhriSimPrepPatch refused supported IsoCell");
        verifyBytecode(AhriSimPrepPatch.CELL, cellStandalone);

        byte[] cellProf = AsmSupport.transform(cellStock, loader, "cell profiler", LiveProfiler::patchCell);
        byte[] cellStacked = AhriSimPrepPatch.transformCell(cellStock, cellProf, loader);
        require(cellStacked != null, "AhriSimPrepPatch refused stacked IsoCell");
        verifyBytecode(AhriSimPrepPatch.CELL, cellStacked);

        require(AhriSimPrepPatch.transformCell(injectNop(cellStock, "updateZombieVocals", "()V"), null, loader) == null,
            "modified updateZombieVocals was accepted");

        byte[] soundStock = readClass(jarPath, AhriSimPrepPatch.SOUND);
        require(AhriSimPrepPatch.transformSound(injectNop(soundStock, "isListenerInRange", "(FFF)Z"), loader) == null,
            "modified listener range was accepted");

        // 5. Wave 2 pins + bytecode verification: ProcessObjects, getNearVehicle, getFarmingPlant, updateBodies
        require(AhriSimPrepPatch.transformCell(injectNop(cellStock, "ProcessObjects", "(Ljava/util/Iterator;)V"), null, loader) == null,
            "modified ProcessObjects was accepted");

        byte[] charStock = readClass(jarPath, AhriSimPrepPatch.CHARACTER);
        byte[] charPatched = AhriSimPrepPatch.transformCharacter(charStock, null, loader);
        require(charPatched != null, "AhriSimPrepPatch refused supported IsoGameCharacter");
        // IsoGameCharacter is verified live under -Xverify:all via AhriSimCheckAgent (isolated loader splits IsoZombie hierarchy)
        Class.forName("zombie.characters.IsoGameCharacter", false, loader).getDeclaredMethods();
        require(AhriSimCheckAgent.charPatched, "AhriSimCheckAgent did not patch live IsoGameCharacter");
        require(AhriSimPrepPatch.transformCharacter(injectNop(charStock, "getNearVehicle", "()Lzombie/vehicles/BaseVehicle;"), null, loader) == null,
            "modified getNearVehicle was accepted");

        byte[] sqStock = readClass(jarPath, AhriSimPrepPatch.SQUARE);
        byte[] sqPatched = AhriSimPrepPatch.transformSquare(sqStock, null, loader);
        require(sqPatched != null, "AhriSimPrepPatch refused supported IsoGridSquare");
        verifyBytecode(AhriSimPrepPatch.SQUARE, sqPatched);
        require(AhriSimPrepPatch.transformSquare(injectNop(sqStock, "getFarmingPlant", "()Lzombie/globalObjects/GlobalObject;"), null, loader) == null,
            "modified getFarmingPlant was accepted");

        byte[] bodyStock = readClass(jarPath, AhriSimPrepPatch.DEAD_BODY);
        byte[] bodyPatched = AhriSimPrepPatch.transformDeadBody(bodyStock, null, loader);
        require(bodyPatched != null, "AhriSimPrepPatch refused supported IsoDeadBody");
        verifyBytecode(AhriSimPrepPatch.DEAD_BODY, bodyPatched);
        require(AhriSimPrepPatch.transformDeadBody(injectNop(bodyStock, "updateBodies", "()V"), null, loader) == null,
            "modified updateBodies was accepted");
        byte[] soundPatched = AhriSimPrepPatch.transformSound(soundStock, loader);
        require(soundPatched != null, "Ahri vocal range hook refused stock SoundManager");
        verifyBytecode(AhriSimPrepPatch.SOUND, soundPatched);
    }

    private static void checkRainSplashes() throws Exception {
        // Set up raining state with a mixed chunk level: 16 exterior solid tiles, 16 indoor, 16 vegetation, 16 null/air
        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        setField(cell, "rainIntensity", 5);
        IsoWorld.instance.currentCell = cell;
        RainManager.rainIntensity = 1.0F;
        IsoCamera.frameState.paused = false;

        IsoChunkLevel level = new IsoChunkLevel();
        IsoChunk chunk = (IsoChunk) UNSAFE.allocateInstance(IsoChunk.class);
        chunk.wx = 10;
        chunk.wy = 10;
        chunk.minLevel = 0;
        chunk.maxLevel = 0;
        chunk.squares = new IsoGridSquare[1][64];
        level.chunk = chunk;
        level.level = 0;
        Arrays.fill(level.rainSplashFrame, -1.0F);
        Arrays.fill(level.rainFlags, (byte) 0);

        for (int i = 0; i < 64; i++) {
            if (i >= 48) {
                level.squares[i] = null; // air
                continue;
            }
            IsoGridSquare sq = (IsoGridSquare) UNSAFE.allocateInstance(IsoGridSquare.class);
            sq.x = 80 + (i & 7);
            sq.y = 80 + (i >>> 3);
            sq.z = 0;
            sq.chunk = chunk;
            sq.isExteriorCache = i < 32;         // 0..31 exterior, 32..47 indoor
            sq.isVegitationCache = (i >= 16 && i < 32); // 16..31 grass/vegetation
            sq.isSolidFloorCache = true;
            setField(sq, "lighting", new IsoGridSquare.ILighting[] {
                new IsoGridSquare.Lighting(), new IsoGridSquare.Lighting(),
                new IsoGridSquare.Lighting(), new IsoGridSquare.Lighting()});
            setField(sq, "lightInfo", new zombie.core.textures.ColorInfo[4]);
            level.squares[i] = sq;
            chunk.squares[0][i] = sq;
        }

        // Run 400 frames of RainSplashGovernor.updateRainSplashes
        int armedExterior = 0;
        for (int f = 1; f <= 400; f++) {
            IsoCamera.frameState.frameCount = f;
            RainSplashGovernor.updateRainSplashes(level);
            for (int i = 0; i < 64; i++) {
                if (level.rainSplashFrame[i] >= 0.0F) {
                    require(i < 16, "splash armed on non-qualifying tile " + i);
                    armedExterior++;
                }
            }
        }
        require(armedExterior > 0, "no splashes armed on exterior solid non-vegetation tiles over 400 frames");

        // A square accepted by cutaway consumes the new-position flag even if its splash is invisible.
        var cutaway = new FBORenderCutaways.ChunkLevelsData(chunk);
        setField(chunk, "cutawayData", cutaway);
        var data = cutaway.getDataForLevel(0);
        data.squareFlags[0][0] = 1;
        data.squareFlags[0][20] = 1;
        data.squareFlags[1][36] = 1;
        Arrays.fill(level.rainSplashFrame, -1.0F);
        level.rainSplashFrame[0] = 0.25F; // exterior, outside line of sight
        level.rainSplashFrame[20] = 0.25F; // vegetation
        level.rainSplashFrame[36] = 0.25F; // indoor
        level.rainSplashFrame[52] = 0.25F; // null air
        level.raining = true;
        Arrays.fill(level.rainFlags, (byte) 6);
        byte[] initial = level.rainFlags.clone();
        byte[][] stockFlags = new byte[2][];
        for (int p = 0; p < 2; p++) {
            level.renderRainSplashes(p);
            stockFlags[p] = level.rainFlags.clone();
        }
        System.arraycopy(initial, 0, level.rainFlags, 0, initial.length);
        for (int p = 0; p < 2; p++) {
            RainSplashGovernor.renderRainSplashes(level, p);
            require(Arrays.equals(stockFlags[p], level.rainFlags), "rain flags differ from stock for player " + p);
        }
    }

    private static void checkCrowdEdgePrewarm() throws Exception {
        // Build a 16x16 grid of real IsoGridSquares with varied wall flags (collideN/collideW)
        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        IsoChunkMap cm = (IsoChunkMap) UNSAFE.allocateInstance(IsoChunkMap.class);
        int width = IsoChunkMap.chunkGridWidth;
        IsoChunk[] chunks = new IsoChunk[width * width];
        setField(cm, "cell", cell);
        setField(cm, "worldX", 12 + width / 2);
        setField(cm, "worldY", 25 + width / 2);
        setField(cm, "xMinTiles", -1);
        setField(cm, "yMinTiles", -1);
        setField(cm, "xMaxTiles", -1);
        setField(cm, "yMaxTiles", -1);
        setField(cm, "chunksSwapB", chunks);
        setField(cm, "chunksSwapA", chunks);
        setField(cm, "ignore", false);

        IsoGridSquare[][] grid = new IsoGridSquare[16][16];
        for (int cy = 0; cy < 2; cy++) {
            for (int cx = 0; cx < 2; cx++) {
                IsoChunk chunk = (IsoChunk) UNSAFE.allocateInstance(IsoChunk.class);
                chunk.wx = 12 + cx;
                chunk.wy = 25 + cy;
                chunk.loaded = true;
                chunk.minLevel = 0;
                chunk.maxLevel = 0;
                chunk.squares = new IsoGridSquare[1][64];
                for (int ly = 0; ly < 8; ly++) {
                    for (int lx = 0; lx < 8; lx++) {
                        int gx = cx * 8 + lx;
                        int gy = cy * 8 + ly;
                        IsoGridSquare sq = (IsoGridSquare) UNSAFE.allocateInstance(IsoGridSquare.class);
                        sq.x = 96 + gx;
                        sq.y = 200 + gy;
                        sq.z = 0;
                        sq.chunk = chunk;
                        PropertyContainer props = new PropertyContainer();
                        if ((gx + gy * 3) % 5 == 0) props.set(IsoFlagType.collideN);
                        if ((gx * 7 + gy) % 4 == 0) props.set(IsoFlagType.collideW);
                        setField(sq, "properties", props);
                        setField(sq, "objects", new ArrayList<>());
                        setField(sq, "specialObjects", new ArrayList<>());
                        setField(sq, "movingObjects", new ArrayList<>());
                        setField(sq, "nav", new IsoGridSquare[8]);
                        chunk.squares[0][ly * 8 + lx] = sq;
                        grid[gx][gy] = sq;
                    }
                }
                chunks[cy * width + cx] = chunk;
            }
        }
        IsoChunkMap[] maps = new IsoChunkMap[4];
        maps[0] = cm;
        setField(cell, "chunkMap", maps);
        IsoPlayer.numPlayers = 1;
        IsoWorld.instance.currentCell = cell;

        // Wire 8 surroundingSquares for each square in [1..14] x [1..14]
        int[] dxs = {0, 1, 1, 1, 0, -1, -1, -1};
        int[] dys = {-1, -1, 0, 1, 1, 1, 0, -1};
        for (int gx = 1; gx < 15; gx++) {
            for (int gy = 1; gy < 15; gy++) {
                IsoGridSquare[] around = grid[gx][gy].getSurroundingSquares();
                for (int d = 0; d < 8; d++) {
                    around[d] = grid[gx + dxs[d]][gy + dys[d]];
                }
            }
        }

        // Populate bucket with 250 moving objects across [2..13] x [2..13]
        MovingObjectUpdateSchedulerUpdateBucket bucket =
            new MovingObjectUpdateSchedulerUpdateBucket(UpdateSchedulerSimulationLevel.FULL);
        List<IsoGridSquare> occupied = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            int gx = 2 + (i % 12);
            int gy = 2 + ((i / 12) % 12);
            IsoGridSquare sq = grid[gx][gy];
            IsoMovingObject obj = (IsoMovingObject) UNSAFE.allocateInstance(IsoMovingObject.class);
            setField(obj, "current", sq);
            setField(obj, "id", i);
            sq.getMovingObjects().add(obj);
            bucket.add(obj);
            if (!occupied.contains(sq)) occupied.add(sq);
        }

        // Arm FrameStamp + CrowdEdgeMemo flags so prewarm and blocked() run on this thread
        zombie.GameWindow.gameThread = Thread.currentThread();
        var ingame = (zombie.gameStates.IngameState) UNSAFE.allocateInstance(zombie.gameStates.IngameState.class);
        ingame.numberTicks = 42L;
        zombie.gameStates.IngameState.instance = ingame;
        CrowdEdgeMemo.active = true;
        CrowdEdgeMemo.gridSquareHooked = true;
        CrowdEdgeMemo.pathfinderHooked = true;
        CrowdEdgeMemo.invalidate(null);

        long beforeBatches = AhriSimPrep.crowdParallelBatches;
        long beforeEdges = AhriSimPrep.crowdEdgesPrewarmed;
        AhriSimPrep.prewarmCrowdEdges(bucket, 0);
        require(AhriSimPrep.crowdParallelBatches > beforeBatches, "crowd edge pre-warm did not run in parallel");
        require(AhriSimPrep.crowdEdgesPrewarmed > beforeEdges, "crowd edge pre-warm stored 0 edges");

        // Verify every occupied (sq, neighbor) pair matches stock isBlockedTo bit-for-bit with cache hits
        long missesBefore = CrowdEdgeMemo.misses.get();
        long hitsBefore = CrowdEdgeMemo.hits.get();
        int checked = 0;
        for (IsoGridSquare sq : occupied) {
            for (IsoGridSquare nb : sq.getSurroundingSquares()) {
                if (nb == null || nb.getMovingObjects().isEmpty()) continue;
                boolean expected = sq.isBlockedTo(nb);
                boolean actual = CrowdEdgeMemo.blocked(sq, nb);
                require(actual == expected, "CrowdEdgeMemo mismatch at (" + sq.x + "," + sq.y + ")->(" + nb.x + "," + nb.y + ")");
                checked++;
            }
        }
        require(checked > 200, "too few crowd edges checked: " + checked);
        require(CrowdEdgeMemo.hits.get() - hitsBefore > checked * 9 / 10,
            "expected >90% pre-warm hits, got " + (CrowdEdgeMemo.hits.get() - hitsBefore) + "/" + checked);
        require(CrowdEdgeMemo.misses.get() - missesBefore < checked / 10,
            "unexpectedly high misses after pre-warm");
    }

    private static void checkZombieVocals() throws Exception {
        zombie.ZomboidFileSystem.instance.init();
        if (zombie.Lua.LuaManager.thread == null) {
            zombie.Lua.LuaManager.thread = new se.krka.kahlua.vm.KahluaThread(
                zombie.Lua.LuaManager.platform, zombie.Lua.LuaManager.env);
        }
        GameServer.server = false;
        SoundManager.instance = (SoundManager) UNSAFE.allocateInstance(SoundManager.class);

        // Two players: player 0 at (100, 200) hearing; player 1 at (300, 400) deaf
        IsoPlayer p0 = (IsoPlayer) UNSAFE.allocateInstance(IsoPlayer.class);
        setPlayerPos(p0, 100.0F, 200.0F, false);
        IsoPlayer p1 = (IsoPlayer) UNSAFE.allocateInstance(IsoPlayer.class);
        setPlayerPos(p1, 300.0F, 400.0F, true);
        IsoPlayer.players[0] = p0;
        IsoPlayer.players[1] = p1;
        IsoPlayer.numPlayers = 2;

        // Build 400 zombies covering all combinations of distance, dead, fakeDead, reanimated, and vocalEvent
        int count = 400;
        ArrayList<IsoZombie> stockZombies = new ArrayList<>(count);
        ArrayList<IsoZombie> ahriZombies = new ArrayList<>(count);
        List<zombie.characters.DummyCharacterSoundEmitter> stockEmitters = new ArrayList<>(count);
        List<zombie.characters.DummyCharacterSoundEmitter> ahriEmitters = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            float zx, zy;
            if (i % 3 == 0) {
                // Near hearing player 0 (within 70 tiles)
                zx = 100.0F + ((i * 13) % 90) - 45.0F;
                zy = 200.0F + ((i * 17) % 90) - 45.0F;
            } else if (i % 3 == 1) {
                // Near deaf player 1 (should NOT trigger vocals!)
                zx = 300.0F + ((i * 7) % 20) - 10.0F;
                zy = 400.0F + ((i * 11) % 20) - 10.0F;
            } else {
                // Far away
                zx = 500.0F + i;
                zy = 600.0F + i;
            }
            boolean dead = (i % 13 == 0);
            boolean fakeDead = (i % 11 == 0);
            boolean reanim = (i % 17 == 0);
            long event = (i % 5 == 0) ? (1000L + i) : 0L;
            boolean playing = (i % 10 == 0);

            IsoZombie sz = makeZombie(zx, zy, dead, fakeDead, reanim, event, playing);
            IsoZombie az = makeZombie(zx, zy, dead, fakeDead, reanim, event, playing);
            stockZombies.add(sz);
            ahriZombies.add(az);
            stockEmitters.add((zombie.characters.DummyCharacterSoundEmitter) sz.getEmitter());
            ahriEmitters.add((zombie.characters.DummyCharacterSoundEmitter) az.getEmitter());
        }

        // Run stock IsoCell.updateZombieVocals()
        IsoCell stockCell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        setField(stockCell, "zombieList", stockZombies);
        clearVocalsManager();
        Method stockMethod = IsoCell.class.getDeclaredMethod("updateZombieVocals");
        stockMethod.setAccessible(true);
        stockMethod.invoke(stockCell);
        List<Integer> stockIndices = snapshotVocalIndices(stockZombies);

        // Run AhriSimPrep.updateZombieVocals()
        IsoCell ahriCell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        setField(ahriCell, "zombieList", ahriZombies);
        clearVocalsManager();
        long beforeBatches = AhriSimPrep.vocalParallelBatches;
        long beforeHits = AhriSimCheckAgent.cacheHits;
        require(AhriSimPrepPatch.rangeHooked, "listener range hook was not installed");
        require(AhriSimPrep.updateZombieVocals(ahriCell), "AhriSimPrep.updateZombieVocals fell back unexpectedly");
        require(AhriSimPrep.vocalParallelBatches > beforeBatches, "vocal scan did not run on FrameWorkers");
        require(AhriSimCheckAgent.cacheHits - beforeHits == count, "stock vocal methods did not use every prepared range");
        require(AhriSimPrep.cachedListenerRange(100f, 200f, 70f) == -1, "listener cache escaped its apply scope");
        List<Integer> ahriIndices = snapshotVocalIndices(ahriZombies);

        require(stockIndices.size() > 50, "too few vocal zombies in test: " + stockIndices.size());
        require(stockIndices.equals(ahriIndices),
            "vocal addCharacter order/set mismatch: stock=" + stockIndices.size() + " ahri=" + ahriIndices.size());
        for (int i = 0; i < count; i++) {
            require(stockZombies.get(i).vocalEvent == ahriZombies.get(i).vocalEvent,
                "vocalEvent mismatch at zombie " + i);
            long ev = (i % 5 == 0) ? (1000L + i) : 0L;
            require(stockEmitters.get(i).isPlaying(ev) == ahriEmitters.get(i).isPlaying(ev),
                "emitter playing state mismatch at zombie " + i);
        }
    }

    private static void setPlayerPos(IsoPlayer p, float x, float y, boolean deaf) throws Exception {
        setField(p, "x", x);
        setField(p, "y", y);
        var traits = new zombie.characters.traits.CharacterTraits();
        if (deaf) traits.add(CharacterTrait.DEAF);
        setField(p, "characterTraits", traits);
    }

    @SuppressWarnings("unchecked")
    private static IsoZombie makeZombie(float x, float y, boolean dead, boolean fakeDead, boolean reanim,
                                        long vocalEvent, boolean playing) throws Exception {
        IsoZombie z = (IsoZombie) UNSAFE.allocateInstance(IsoZombie.class);
        setField(z, "x", x);
        setField(z, "y", y);
        setField(z, "health", dead ? 0.0F : 1.0F);
        setField(z, "fakeDead", fakeDead);
        setField(z, "reanimatedForGrappleOnly", reanim);
        z.vocalEvent = vocalEvent;
        var emitter = new zombie.characters.DummyCharacterSoundEmitter(z);
        if (playing && vocalEvent != 0L) {
            Field sounds = zombie.characters.DummyCharacterSoundEmitter.class.getDeclaredField("sounds");
            sounds.setAccessible(true);
            ((java.util.HashMap<Long, String>) sounds.get(emitter)).put(vocalEvent, "vocal");
        }
        setField(z, "emitter", emitter);
        return z;
    }

    @SuppressWarnings("unchecked")
    private static void clearVocalsManager() throws Exception {
        Field added = ZombieVocalsManager.class.getDeclaredField("added");
        added.setAccessible(true);
        ((java.util.Set<?>) added.get(ZombieVocalsManager.instance)).clear();
        Field objects = ZombieVocalsManager.class.getDeclaredField("objects");
        objects.setAccessible(true);
        ((List<?>) objects.get(ZombieVocalsManager.instance)).clear();
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> snapshotVocalIndices(ArrayList<IsoZombie> source) throws Exception {
        Field objects = ZombieVocalsManager.class.getDeclaredField("objects");
        objects.setAccessible(true);
        List<Object> list = (List<Object>) objects.get(ZombieVocalsManager.instance);
        Field objField = null;
        List<Integer> out = new ArrayList<>(list.size());
        for (Object owd : list) {
            if (objField == null) {
                objField = owd.getClass().getDeclaredField("character");
                objField.setAccessible(true);
            }
            Object o = objField.get(owd);
            int idx = -1;
            for (int i = 0; i < source.size(); i++) {
                if (source.get(i) == o) { idx = i; break; }
            }
            require(idx >= 0, "unexpected zombie in ZombieVocalsManager");
            out.add(idx);
        }
        return out;
    }

    private static void checkNearVehicleParity() throws Exception {
        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        java.util.HashSet<zombie.vehicles.BaseVehicle> vehSet = new java.util.HashSet<>();
        setField(cell, "vehicles", vehSet);
        IsoCell prevCell = IsoWorld.instance.currentCell;
        IsoWorld.instance.currentCell = cell;
        try {
            IsoZombie z = (IsoZombie) UNSAFE.allocateInstance(IsoZombie.class);
            setField(z, "x", 50.0F);
            setField(z, "y", 50.0F);
            setField(z, "z", 0.0F);

            // 0 vehicles -> fast null
            long fast0 = AhriSimPrep.nearVehicleFastHits;
            require(AhriSimPrep.getNearVehicleFast(z) == null, "0 vehicles must return null");
            require(AhriSimPrep.nearVehicleFastHits == fast0 + 1, "0 vehicles must count fast hit");

            // 1 far vehicle -> fast null
            zombie.vehicles.BaseVehicle vFar = makeVehicle(80.0F, 80.0F, 0.0F);
            vehSet.add(vFar);
            require(AhriSimPrep.getNearVehicleFast(z) == null, "far vehicle must return null");

            // 1 near vehicle on different Z -> fast null
            zombie.vehicles.BaseVehicle vUp = makeVehicle(51.0F, 50.0F, 1.0F);
            vehSet.add(vUp);
            require(AhriSimPrep.getNearVehicleFast(z) == null, "different Z vehicle must return null");

            // 1 near vehicle on same Z -> returns exact vehicle
            zombie.vehicles.BaseVehicle vNear = makeVehicle(52.0F, 50.0F, 0.0F);
            vehSet.add(vNear);
            require(AhriSimPrep.getNearVehicleFast(z) == vNear, "single near vehicle must match exactly");

            // 2 near vehicles -> returns FALLBACK so stock chunk-order tie-breaker runs
            zombie.vehicles.BaseVehicle vNear2 = makeVehicle(49.0F, 50.0F, 0.0F);
            vehSet.add(vNear2);
            long fbBefore = AhriSimPrep.nearVehicleFallbacks;
            require(AhriSimPrep.getNearVehicleFast(z) == AhriSimPrep.FALLBACK, "2 near vehicles must fall back to stock");
            require(AhriSimPrep.nearVehicleFallbacks == fbBefore + 1, "2 near vehicles must record fallback");
            System.out.println("ok   nearVehicle fast path: 0/far/diffZ/1-near/2-near-fallback match stock");
        } finally {
            IsoWorld.instance.currentCell = prevCell;
        }
    }

    private static zombie.vehicles.BaseVehicle makeVehicle(float x, float y, float z) throws Exception {
        zombie.vehicles.BaseVehicle v = (zombie.vehicles.BaseVehicle) UNSAFE.allocateInstance(zombie.vehicles.BaseVehicle.class);
        setField(v, "x", x);
        setField(v, "y", y);
        setField(v, "z", z);
        zombie.scripting.objects.VehicleScript script = (zombie.scripting.objects.VehicleScript) UNSAFE.allocateInstance(zombie.scripting.objects.VehicleScript.class);
        setField(v, "script", script);
        zombie.pathfind.VehiclePoly poly = new zombie.pathfind.VehiclePoly();
        poly.x1 = x - 0.5F; poly.y1 = y - 0.5F;
        poly.x2 = x + 0.5F; poly.y2 = y - 0.5F;
        poly.x3 = x + 0.5F; poly.y3 = y + 0.5F;
        poly.x4 = x - 0.5F; poly.y4 = y + 0.5F;
        poly.z = z;
        setField(v, "poly", poly);
        IsoChunk chunk = (IsoChunk) UNSAFE.allocateInstance(IsoChunk.class);
        ArrayList<zombie.vehicles.BaseVehicle> cv = new ArrayList<>();
        cv.add(v);
        setField(chunk, "vehicles", cv);
        v.chunk = chunk;
        return v;
    }

    private static void checkFarmingPlantParity() throws Exception {
        AhriSimPrep.clearCaches();
        IsoGridSquare sq = (IsoGridSquare) UNSAFE.allocateInstance(IsoGridSquare.class);
        sq.x = 12;
        sq.y = 34;
        sq.z = 0;

        // No farming system registered yet -> fast O(1) null matching stock
        long nullsBefore = AhriSimPrep.farmingFastNulls;
        Object fast = AhriSimPrep.getFarmingPlantFast(sq);
        Object stock = sq.getFarmingPlant();
        require(fast == stock && fast == null, "empty farming system mismatch");
        require(AhriSimPrep.farmingFastNulls > nullsBefore, "empty farming system did not hit fast null path");
        var systemsField = zombie.globalObjects.SGlobalObjects.class.getDeclaredField("systems");
        systemsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var systems = (ArrayList<zombie.globalObjects.SGlobalObjectSystem>) systemsField.get(null);
        var old = new zombie.globalObjects.SGlobalObjectSystem("farming");
        var replacement = new zombie.globalObjects.SGlobalObjectSystem("farming");
        var saved = new ArrayList<>(systems);
        try {
            systems.clear();
            systems.add(old);
            AhriSimPrep.getFarmingPlantFast(sq);
            var cached = AhriSimPrep.class.getDeclaredField("cachedFarmingSys");
            cached.setAccessible(true);
            require(cached.get(null) == old, "farming cache did not bind registered system");
            systems.set(0, replacement);
            AhriSimPrep.getFarmingPlantFast(sq);
            require(cached.get(null) == replacement, "same-count farming replacement retained stale system");
        } finally {
            systems.clear();
            systems.addAll(saved);
            AhriSimPrep.clearCaches();
        }
        System.out.println("ok   farmingPlant fast path: cached system lookup matches stock");
    }

    private static final List<Integer> animalLog = new ArrayList<>();
    private static int failAnimal = -1;

    static final class StubAnimal extends zombie.characters.animals.IsoAnimal {
        final int id;
        final boolean hooked;
        StubAnimal(int id, boolean hooked) {
            super(null);
            this.id = id;
            this.hooked = hooked;
        }
        @Override public boolean isOnHook() { return hooked; }
        @Override public void updateVocalProperties() { animalLog.add(id * 10 + 1); }
        @Override public void updateLoopingSounds() {
            animalLog.add(id * 10 + 2);
            if (id == failAnimal) throw new IllegalStateException("injected animal apply failure");
        }
    }

    private static void checkAnimalVocalsParity() throws Exception {
        AhriSimPrep.clearCaches();
        IsoCell cell = (IsoCell) UNSAFE.allocateInstance(IsoCell.class);
        java.util.HashSet<IsoMovingObject> objects = new java.util.HashSet<>();
        setField(cell, "objectList", objects);
        for (int i = 0; i < 300; i++) {
            objects.add((IsoZombie) UNSAFE.allocateInstance(IsoZombie.class));
        }
        for (int i = 0; i < 6; i++) {
            StubAnimal a = (StubAnimal) UNSAFE.allocateInstance(StubAnimal.class);
            setField(a, "id", i + 1);
            setField(a, "hooked", (i % 3 == 0));
            objects.add(a);
        }

        // Compute expected stock iteration order
        List<Integer> expected = new ArrayList<>();
        animalLog.clear();
        for (IsoMovingObject obj : objects) {
            if (obj instanceof zombie.characters.animals.IsoAnimal a && !a.isOnHook()) {
                a.updateVocalProperties();
                a.updateLoopingSounds();
            }
        }
        expected.addAll(animalLog);

        // Tick 1: rebuilds index
        animalLog.clear();
        long rebuilds0 = AhriSimPrep.animalCacheRebuilds;
        long hits0 = AhriSimPrep.animalCacheHits;
        AhriSimPrep.updateAnimalVocals(cell);
        require(animalLog.equals(expected), "animal vocal rebuild order mismatch");
        require(AhriSimPrep.animalCacheRebuilds == rebuilds0 + 1, "expected 1 animal cache rebuild");

        // Tick 2: unchanged HashSet.modCount -> cache hit, skips 300 zombies
        animalLog.clear();
        AhriSimPrep.updateAnimalVocals(cell);
        require(animalLog.equals(expected), "animal vocal cached order mismatch");
        require(AhriSimPrep.animalCacheHits == hits0 + 1, "expected animal cache hit");

        // Mutate objectList -> modCount bumps -> rebuilds cleanly
        StubAnimal added = (StubAnimal) UNSAFE.allocateInstance(StubAnimal.class);
        setField(added, "id", 99);
        setField(added, "hooked", false);
        objects.add(added);
        animalLog.clear();
        for (IsoMovingObject obj : objects) {
            if (obj instanceof zombie.characters.animals.IsoAnimal a && !a.isOnHook()) {
                a.updateVocalProperties();
                a.updateLoopingSounds();
            }
        }
        List<Integer> expected2 = new ArrayList<>(animalLog);
        animalLog.clear();
        AhriSimPrep.updateAnimalVocals(cell);
        require(animalLog.equals(expected2), "animal vocal post-mutation order mismatch");
        require(AhriSimPrep.animalCacheRebuilds == rebuilds0 + 2, "expected rebuild after HashSet mutation");
        failAnimal = expected2.get(2) / 10;
        animalLog.clear();
        boolean threw = false;
        try {
            AhriSimPrep.updateAnimalVocals(cell);
        } catch (IllegalStateException expectedFailure) {
            threw = true;
        } finally {
            failAnimal = -1;
        }
        require(threw && animalLog.equals(expected2.subList(0, 4)), "animal failure restarted an already applied vocal pass");
        System.out.println("ok   animalVocals index: rebuild/hit/invalidation match stock exact order");
    }

    private static void checkDeadBodiesParity() throws Exception {
        // Test parallel classification + ordered apply across 100 human corpses
        int total = 100;
        float hoursRemoval = 216.0F;
        zombie.SandboxOptions.instance.hoursForCorpseRemoval.setValue(hoursRemoval);
        zombie.GameTime gt = zombie.GameTime.getInstance();
        gt.setNightsSurvived(4);
        gt.setTimeOfDay(11.0F);
        gt.setStartTimeOfDay(7.0F);
        float worldAge = (float) gt.getWorldAgeHours();
        zombie.network.ServerOptions.instance.removePlayerCorpsesOnCorpseRemoval.setValue(false);

        zombie.network.id.ObjectIDManager.getInstance().clear();
        List<zombie.iso.objects.IsoDeadBody> bodies = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            zombie.iso.objects.IsoDeadBody b = (zombie.iso.objects.IsoDeadBody) UNSAFE.allocateInstance(zombie.iso.objects.IsoDeadBody.class);
            zombie.core.skinnedmodel.visual.HumanVisual hv = new zombie.core.skinnedmodel.visual.HumanVisual(null);
            setField(b, "baseVisual", hv);
            setField(b, "wasZombie", true);
            setField(b, "zombieRotStageAtDeath", 1);
            if (i == 10) {
                // Future deathTime -> should clamp to worldAge and reset rot stage
                b.setDeathTime(worldAge + 5.0F);
                hv.zombieRotStage = 2;
            } else if (i == 25) {
                // Past 1 rot stage (72h) -> needs rot stage 1 -> 2
                b.setDeathTime(worldAge - 80.0F);
                hv.zombieRotStage = 1;
            } else {
                // Unchanged fresh corpse (age = 10h, stage = 1) -> skipped by worker filter!
                b.setDeathTime(worldAge - 10.0F);
                hv.zombieRotStage = 1;
            }
            zombie.network.id.ObjectID id = zombie.network.id.ObjectIDManager.createObjectID(zombie.network.id.ObjectIDType.DeadBody);
            setField(id, "id", i + 1L);
            setField(b, "id", id);
            zombie.network.id.ObjectIDManager.getInstance().addObject(b);
            bodies.add(b);
        }

        long scanned0 = AhriSimPrep.bodiesScanned;
        long skipped0 = AhriSimPrep.bodiesSkipped;
        boolean handled = AhriSimPrep.updateDeadBodies();
        require(handled, "updateDeadBodies should handle 100 human corpses");
        require(AhriSimPrep.bodiesScanned - scanned0 == total, "expected 100 bodies scanned");
        require(AhriSimPrep.bodiesSkipped - skipped0 == total - 2, "expected 98 unchanged bodies skipped, got " + (AhriSimPrep.bodiesSkipped - skipped0));
        require(bodies.get(10).getDeathTime() == worldAge && bodies.get(10).getHumanVisual().zombieRotStage == 1,
            "future deathTime corpse not clamped cleanly");
        require(bodies.get(25).getHumanVisual().zombieRotStage == 2,
            "rotting corpse did not advance from stage 1 to stage 2");
        require(bodies.get(0).getHumanVisual().zombieRotStage == 1,
            "fresh corpse unexpectedly mutated");
        var rotting = AhriSimPrep.class.getDeclaredField("mhBodyUpdateRotting");
        rotting.setAccessible(true);
        Object saved = rotting.get(null);
        var injected = java.lang.invoke.MethodHandles.lookup().findStatic(AhriSimCheck.class, "failRotting",
            java.lang.invoke.MethodType.methodType(void.class, zombie.iso.objects.IsoDeadBody.class, float.class, float.class));
        bodies.get(10).setDeathTime(worldAge + 5f);
        boolean threw = false;
        try {
            rotting.set(null, injected);
            AhriSimPrep.updateDeadBodies();
        } catch (IllegalStateException expected) {
            threw = true;
        } finally {
            rotting.set(null, saved);
        }
        require(threw && bodies.get(10).getDeathTime() == worldAge, "corpse fallback retried an already applied transition");
        zombie.network.id.ObjectIDManager.getInstance().clear();
        System.out.println("ok   deadBodies parallel filter: 98/100 unchanged skipped, 2 transitions applied identically to stock");
    }

    private static void failRotting(zombie.iso.objects.IsoDeadBody body, float worldAge, float hoursPerStage) {
        throw new IllegalStateException("injected corpse apply failure");
    }

    private static byte[] readClass(String jarPath, String internalName) throws Exception {
        try (var jar = new JarFile(jarPath);
             var in = jar.getInputStream(jar.getJarEntry(internalName + ".class"))) {
            return in.readAllBytes();
        }
    }

    private static byte[] injectNop(byte[] bytes, String name, String desc) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        AsmSupport.findMethod(node, name, desc).instructions.insert(new InsnNode(Opcodes.NOP));
        var out = new ClassWriter(0);
        node.accept(out);
        return out.toByteArray();
    }

    private static void verifyBytecode(String owner, byte[] bytes) throws Exception {
        String name = owner.replace('/', '.');
        var isolated = new ClassLoader(AhriSimCheck.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                if (n.equals(name)) {
                    synchronized (getClassLoadingLock(n)) {
                        Class<?> c = findLoadedClass(n);
                        return c != null ? c : defineClass(n, bytes, 0, bytes.length);
                    }
                }
                return super.loadClass(n, resolve);
            }
        };
        Class<?> c = Class.forName(name, false, isolated);
        require(c.getClassLoader() == isolated, "patched class not loaded from isolated bytes");
        c.getDeclaredMethods();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name + " on " + target.getClass().getName());
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static Unsafe unsafe() {
        try {
            Field f = Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            return (Unsafe) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
