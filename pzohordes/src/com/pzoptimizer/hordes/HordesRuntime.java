package com.pzoptimizer.hordes;

import com.pzoptimizer.PZOLogger;
import java.util.concurrent.ThreadLocalRandom;
import se.krka.kahlua.vm.KahluaTable;
import zombie.GameTime;
import zombie.SandboxOptions;
import zombie.characters.IsoPlayer;
import zombie.characters.IsoZombie;
import zombie.iso.IsoCell;
import zombie.iso.IsoChunkMap;
import zombie.iso.IsoMetaChunk;
import zombie.iso.IsoMetaGrid;
import zombie.iso.IsoWorld;
import zombie.iso.zones.Zone;
import zombie.network.GameClient;
import zombie.network.GameServer;
import zombie.popman.ZombiePopulationManager;
import zombie.world.moddata.GlobalModData;

final class HordesRuntime implements HordeRoutes.Terrain {
    private static final String STATE = "PZOHordes";
    private static final String NEXT_HOUR = "nextHour";
    private static final int MIN_PLAYER_BUFFER = 144;
    private static final int STREAMING_PADDING = 64;

    private final IsoMetaGrid grid;
    private final IsoCell cell;

    private HordesRuntime(IsoMetaGrid grid, IsoCell cell) {
        this.grid = grid;
        this.cell = cell;
    }

    static void recordDeath(Object source, HordeBehavior behavior) {
        if (GameClient.client || !(source instanceof IsoZombie zombie)) return;
        double now = GameTime.getInstance().getWorldAgeHours();
        float x = zombie.getX();
        float y = zombie.getY();
        if (Double.isFinite(now) && now >= 0.0 && Float.isFinite(x) && Float.isFinite(y)) {
            behavior.recordDeath((int) Math.floor(x), (int) Math.floor(y), now);
        }
    }

    static void pulse(int interval, int maxCount, KahluaTable options, HordeBehavior behavior) {
        if (GameClient.client || IsoWorld.getZombiesDisabled()
                || SandboxOptions.instance.zombieConfig.populationMultiplier.getValue() <= 0.0) return;

        IsoWorld world = IsoWorld.instance;
        if (world == null || world.getCell() == null || world.getMetaGrid() == null) return;
        GameTime clock = GameTime.getInstance();
        double now = clock.getWorldAgeHours();
        if (!Double.isFinite(now) || now < 0.0) return;

        KahluaTable data = GlobalModData.instance.getOrCreate(STATE);
        Object next = data.rawget(NEXT_HOUR);
        if (!(next instanceof Number deadline) || !Double.isFinite(deadline.doubleValue())) {
            data.rawset(NEXT_HOUR, HordeSchedule.next(now, interval, ThreadLocalRandom.current()));
            return;
        }
        if (now < deadline.doubleValue()) return;
        if (!HordeBehavior.allowsStart(options, clock.isNight())) return;

        ThreadLocalRandom random = ThreadLocalRandom.current();
        IsoPlayer anchor = choosePlayer(random);
        if (anchor == null) {
            data.rawset(NEXT_HOUR, now + HordeSchedule.ROUTE_RETRY_HOURS);
            return;
        }

        int x = (int) Math.floor(anchor.getX());
        int y = (int) Math.floor(anchor.getY());
        boolean giveBreathingRoom = HordeBehavior.enabled(options, "BreathingRoom");
        if (giveBreathingRoom && behavior.recovering(x, y, now)) return;

        long start = System.nanoTime();
        HordesRuntime terrain = new HordesRuntime(world.getMetaGrid(), world.getCell());
        HordeRoutes.Target noise = HordeBehavior.noiseTarget(options, now, x, y);
        if (noise != null && giveBreathingRoom && behavior.recovering(noise.x(), noise.y(), now)) noise = null;
        HordeRoutes.Route route = HordeRoutes.find(x, y, terrain, random, noise);
        if (route == null) {
            data.rawset(NEXT_HOUR, now + HordeSchedule.ROUTE_RETRY_HOURS);
            return;
        }

        // Advance from now so time skips and large updates cannot queue missed migrations.
        data.rawset(NEXT_HOUR, HordeSchedule.next(now, interval, random));
        int count = HordeSchedule.count(maxCount, random);
        ZombiePopulationManager.instance.createHordeInAreaTo(route.spawnX(), route.spawnY(),
                HordeRoutes.SPAWN_SIZE, HordeRoutes.SPAWN_SIZE, route.targetX(), route.targetY(), count);
        PZOLogger.info("[PZO Hordes] Submitted " + count + " zombies from " + route.spawnX() + "," + route.spawnY()
                + " toward " + route.targetX() + "," + route.targetY() + " at world hour " + now
                + (route.followingNoise() ? " (noise)" : "")
                + " in " + (System.nanoTime() - start) / 1_000 + " us");
    }

    private static int playerCount() {
        return GameServer.server ? GameServer.Players.size() : IsoPlayer.numPlayers;
    }

    private static IsoPlayer player(int index) {
        return GameServer.server ? GameServer.Players.get(index) : IsoPlayer.players[index];
    }

    private static IsoPlayer choosePlayer(ThreadLocalRandom random) {
        int size = playerCount();
        if (size == 0) return null;
        int index = random.nextInt(size);
        for (int i = 0; i < size; i++) {
            IsoPlayer player = player(index);
            if (player != null && !player.isDead() && !player.isGhostMode()
                    && Float.isFinite(player.getX()) && Float.isFinite(player.getY())) return player;
            if (++index == size) index = 0;
        }
        return null;
    }

    @Override
    public boolean canSpawn(int x, int y) {
        if (cell.getChunkForGridSquare(x, y, 0) != null) return false;
        int size = playerCount();
        for (int i = 0; i < size; i++) {
            IsoPlayer player = player(i);
            if (player == null) continue;
            int width = GameServer.server ? player.onlineChunkGridWidth : IsoChunkMap.chunkGridWidth;
            int buffer = Math.max(MIN_PLAYER_BUFFER, width * HordeRoutes.CHUNK_SIZE / 2 + STREAMING_PADDING)
                    + HordeRoutes.SPAWN_SIZE / 2;
            if (Math.abs(player.getX() - x) <= buffer && Math.abs(player.getY() - y) <= buffer) return false;
        }
        return true;
    }

    @Override
    public HordeRoutes.Ground groundAt(int x, int y) {
        if (x < 0 || y < 0) return HordeRoutes.Ground.UNSUITABLE;
        IsoMetaChunk chunk = grid.getChunkDataFromTile(x, y);
        if (chunk == null) return HordeRoutes.Ground.UNSUITABLE;
        HordeRoutes.Ground ground = HordeRoutes.Ground.UNSUITABLE;
        for (int i = 0; i < chunk.getZonesSize(); i++) {
            Zone zone = chunk.getZone(i);
            switch (zone.getType()) {
                case "Nav", "TownZone":
                    if (zone.contains(x, y, 0)) ground = HordeRoutes.Ground.ROAD_OR_TOWN;
                    break;
                case "WaterZone":
                    if (zone.contains(x, y, 0)) return HordeRoutes.Ground.UNSUITABLE;
                    break;
                case "Forest", "DeepForest", "Vegitation", "FarmLand", "Farm":
                    if (ground == HordeRoutes.Ground.UNSUITABLE && zone.contains(x, y, 0)) {
                        ground = HordeRoutes.Ground.OPEN;
                    }
                    break;
                default:
                    break;
            }
        }
        return ground;
    }

    @Override
    public boolean isMapped(int x, int y) {
        return x >= 0 && y >= 0 && grid.isValidSquare(x, y);
    }
}
