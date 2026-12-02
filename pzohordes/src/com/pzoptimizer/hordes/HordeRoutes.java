package com.pzoptimizer.hordes;

import java.util.random.RandomGenerator;

final class HordeRoutes {
    static final int CHUNK_SIZE = 8;
    static final int SPAWN_SIZE = 4;
    static final int MAX_ATTEMPTS = 32;
    private static final int NOISE_ATTEMPTS = MAX_ATTEMPTS / 2;
    private static final int MIN_NOISE_ROUTE_LENGTH = 128;

    enum Ground { UNSUITABLE, OPEN, ROAD_OR_TOWN }

    interface Terrain {
        boolean canSpawn(int x, int y);
        Ground groundAt(int x, int y);
        boolean isMapped(int x, int y);
    }

    record Route(int spawnX, int spawnY, int targetX, int targetY, boolean followingNoise) {}
    record Target(int x, int y) {}

    private HordeRoutes() {}

    static Route find(int x, int y, Terrain terrain, RandomGenerator random, Target noise) {
        if (noise == null) return findRoutes(x, y, terrain, random, MAX_ATTEMPTS, null);
        Route directed = findRoutes(x, y, terrain, random, NOISE_ATTEMPTS, noise);
        return directed != null ? directed : findRoutes(x, y, terrain, random, MAX_ATTEMPTS - NOISE_ATTEMPTS, null);
    }

    private static Route findRoutes(int x, int y, Terrain terrain, RandomGenerator random, int attempts, Target noise) {
        Route best = null;
        int bestScore = -1;
        Ground noiseGround = noise == null ? null : terrain.groundAt(noise.x(), noise.y());
        for (int i = 0; i < attempts; i++) {
            double direction = random.nextDouble(2.0 * Math.PI);
            double dx = Math.cos(direction);
            double dy = Math.sin(direction);
            int distance = random.nextInt(208, 353);
            int originX = chunkCenter(x + (int) Math.round(dx * distance));
            int originY = chunkCenter(y + (int) Math.round(dy * distance));
            Ground origin = terrain.groundAt(originX, originY);
            if (origin == Ground.UNSUITABLE) continue;

            int targetX;
            int targetY;
            Ground target;
            if (noise != null) {
                targetX = noise.x();
                targetY = noise.y();
                target = noiseGround;
                if (target == Ground.UNSUITABLE) {
                    targetX += random.nextInt(-40, 41);
                    targetY += random.nextInt(-40, 41);
                    target = terrain.groundAt(targetX, targetY);
                }
                int fromX = targetX - originX;
                int fromY = targetY - originY;
                if (fromX * fromX + fromY * fromY < MIN_NOISE_ROUTE_LENGTH * MIN_NOISE_ROUTE_LENGTH) continue;
            } else {
                // Offset the route from the player so the herd can pass nearby in either direction.
                int onward = random.nextInt(96, 193);
                int offset = random.nextInt(80, 145) * (random.nextBoolean() ? 1 : -1);
                targetX = x + (int) Math.round(-dx * onward - dy * offset);
                targetY = y + (int) Math.round(-dy * onward + dx * offset);
                target = terrain.groundAt(targetX, targetY);
            }
            if (target == Ground.UNSUITABLE) continue;
            int score = (target == Ground.ROAD_OR_TOWN ? 2 : 0) + (origin == Ground.ROAD_OR_TOWN ? 1 : 0);
            if (score <= bestScore || !terrain.canSpawn(originX, originY)) continue;

            boolean mapped = true;
            for (int step = 1; step <= 3; step++) {
                if (!terrain.isMapped(originX + (targetX - originX) * step / 4,
                        originY + (targetY - originY) * step / 4)) {
                    mapped = false;
                    break;
                }
            }
            if (mapped) {
                best = new Route(originX - SPAWN_SIZE / 2, originY - SPAWN_SIZE / 2, targetX, targetY, noise != null);
                if (score == 3) return best;
                bestScore = score;
            }
        }
        return best;
    }

    private static int chunkCenter(int tile) {
        return Math.floorDiv(tile, CHUNK_SIZE) * CHUNK_SIZE + CHUNK_SIZE / 2;
    }
}
