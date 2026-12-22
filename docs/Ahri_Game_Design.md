# Ahri Game

Status: 22 December 2026. Steps 1, 2, 3.1, 3.2, 3.3 (`TileReplay`), 3.4 (`AhriShadowPrep`), 3.5 (`TileParallel` + `ModDrawLists` splicing + `RainSplashGovernor`), 3.6 (`ChunkTextureKeep` + `AhriPreDrawChecksPatch`), Step 4 (`AhriSimPrep`: crowd edges, zombie vocals, near-vehicle filter, farming plant cache, animal vocal index, dead-body parallel filter), and Step 5 (`AhriFrameOverlap`, opt-in `-Dpzo.ahriOverlap=true` single-player snapshot pipeline awaiting live latency measurement) are written and pass all offline parity checks (`tests/ahrigame`, `tests/pzoepace`, `tests/modelvalues`, `tests/shadowprep`, `tests/tilepass`, `tests/moddrawlists`, `tests/tilereplay`, `tests/ahrisim`, `tests/ahrioverlap`).

Ahri has two halves under one toggle:

- **Ahri Render** owns the render thread ([Ahri_Render_PZO.md](Ahri_Render_PZO.md)).
- **Ahri Game** owns the game thread: the order work runs in each frame, what runs on other cores, and what is reused
  instead of worked out again.

## Where the game thread's time goes

Run `ahri_passes_1`: day and night storm with a horde, 8,458 samples. Shares are of the game thread and nest.

| Work | Share |
| --- | --- |
| Building the frame | 54.2% |
| - drawing the tile pass (`performRenderTiles`) | 30.4% |
| - - zombies and other moving objects | 8.5% |
| - - see-through objects | 7.8% |
| - - chunk baking (`renderOneChunk`) | 3.7% |
| - checks before drawing (`runChecks`) | 12.7% |
| - - PZOE's per-pixel lighting | 10.0% |
| Simulation | 35.1% |
| Startup caught in the recording | about 7.6% |

## Rules

1. **The game's rules, Lua and mods stay on the game thread, in their usual order.** Ahri owns the schedule, not the rules.
2. **Read on many cores, apply on one.** Workers only read the world and write to their own buffers. Results are applied
   on the game thread in the order the game would have made them.
3. **Mod drawing is recorded and put back in its place** (`ModDrawLists`). Nothing moves across a mod's drawing point.
4. **Only known cases take the new path.** An object type, highlight or colour Ahri doesn't know is drawn the game's way.
5. **Every takeover is compared with the game's own result** offline, and by sampling in game where that's cheap.
   Repeated differences turn it off for the session.
6. **A mod that changes the same method wins**, through the existing stand-down. Split screen, multiplayer and a mod's own
   3D view keep the game's path until each is tested.
7. All per-frame work on other cores goes through `FrameWorkers`.

## What the toggle covers

The existing game thread gains moved under the Ahri card. With Ahri off, the game runs these steps its own way. PZO ships
with this once Ahri works.

**Follow Ahri, no card of their own (33).** Same result, less work.

- Frame building: cutaway walls, cutaway check, cutaway re-draw filter, occlusion grid, fog walk, lighting once per update,
  lamp lights, puddle squares and their workers, puddle re-draw filter, see-through sorting, camera check, bone maps,
  palette copy, model order, parallel see-through tiles, parallel character models, bone index, light and sight memos.
- Simulation: bones on workers, action variables on workers, other mods' animation conditions, silent zombies, crowd edges,
  travel statistics, noise sweep, fish noises, character update trims, objects in use, player sight, animal sight index,
  component lookups.

**Keep a card, which needs Ahri (10).** A player can notice these: 60 Hz simulation, unseen zombies, idle zombies,
hidden zombie poses, off-screen zombies, distant animation, half-rate bones, far door checks, arrival pacing, low puddle
re-draw pacing.

**Not moved.** Loading, memory, textures, Lua, pathfinding, and how distant things look. Separate Lists for Mod Drawing
keeps its own card until step 3 uses it. Small always-on fixes that never had a card are also unchanged.

In code: `AhriGame` (live options) and `LaunchOptimization.followsAhriGame` / `needsAhriGame` (options read at launch). The
Lua list is `partOfAhri` in `MPOptim_SettingsRegistry.lua`. `tests/ahrigame` fails if they differ. `-Dpzo.ahriGame=false`
turns off this half alone, for testing.

## Step 1: PZOE's lighting cost (written)

Five jobs did a slice of the map every frame, or walked every object in the loaded area 30 times a second:

| Job | Share before | Change |
| --- | --- | --- |
| Refresh one light map column | 2.4% | 60 a second |
| Floor colours for bounce light | 1.6% | 60 a second |
| Walk of every object for the fog | 1.35% | every 8th step, then a short list of who is near |
| Fog's wall map | 1.3% | 60 a second |
| Scorch marks | 0.3% | 60 a second |

The four paced jobs take turns, so they don't share a frame. At 60 FPS and below they run every frame as before. At about
300 FPS this should take 5 to 6 points off the 10. That's worked out from the profile, not measured. The gain shrinks as
FPS drops towards 60.

The catch: above 60 FPS a change with no event of its own can take as long to show as it does at 60 FPS. A character that
appears out of nowhere next to the player parts the fog up to a quarter of a second late.

Check: `tests/pzoepace`.

## Step 3: frame building, in this order

1. **Character values written once (written).** `ModelSnow.initModel` was 4.4%, and 2.5% of that was storing every value a
   second time under its name in the game's property map. With Ahri on there's only the packed copy. The instanced zombie
   batch, the one thing that reads the names, gets them filled in from it. The check that merges a zombie's identical
   layers compares the packed copy too, or layers with different snow would have merged. Saves at most the 2.5 points.
2. **One owner lookup per character (written).** A zombie's body, hair and clothes each looked up the same snow, water and
   gore state. `ModelSnow.initSlot` looks it up once. Under a point.
3. **Keep what hasn't changed (written, 22 December 2026).** `com.pzoptimizer.drawplan.TileReplay` records pure static `IsoObject` `TextureDraw` sequences (2-way set-associative table, deferred post-join commit, invalidation on camera chunk/square/zoom/ambient/lighting/cutaway/alpha/texture/ObjectPicker/blackout/obscuring/ModDrawLists, smooth camera pan translation, and periodic parity self-check that disables for the session on mismatch). Recordings require matching incoming game GL state and carried sprite state, with no net change to either. Force-rendered tiles and shader operations use stock. Offline check: `tests/tilereplay`.
4. **Moving objects on workers (written, 22 December 2026).** `AhriShadowPrep` + `AhriShadowPrepPatch` (pinned
   `FBORenderShadows.addShadow` and `renderMain(int)` on 42.23) replaces the O(N^2) `ArrayList.remove(i--)` loop in
   `renderMain(int z)` with O(N) in-place compaction, defers slope and 4-corner depth math to `renderMain(int z)`,
   warms `PropertyContainer.initSurface()` safely on the game thread once per shadow, eliminates duplicate
   `getGridSquare` and `ThreadLocal` `IsoDepthHelper` lookups, and runs the batch across `FrameWorkers.run` when
   `count >= 24`. A worker failure switches preparation to the game thread, including shadows already queued for other floors.
   Offline check: `tests/shadowprep` (bit-for-bit parity across flat and N/S/W/E sloped squares, multi-Z
   compaction, sequential and parallel batches, standalone and stacked with `AhriShadowBatchPatch`).
5. **The tile pass on workers (written, 22 December 2026).** `com.pzoptimizer.drawplan` runs tile draw-plan construction on `FrameWorkers` (`tests/tilepass`, `tests/framecapture`), and `TileParallel` materializes eligible cached static tile draws into per-chunk `TileDrawBuffer`s on `FrameWorkers` and splices contiguous runs into `SpriteRenderState` in place via `ModDrawLists.spliceRange` without crossing any `ModDrawLists` boundary (`tests/tilereplay`). Each entry is revalidated against the live object, lighting, cutaway and GL state before splicing. In addition, `RainSplashGovernor` (updated 22 December 2026) filters indoor, vegetation and air squares before arming splashes in `IsoChunkLevel.updateRainSplashes` and hooks `IsoChunkLevel.renderRainSplashes(int)` to read `level.squares[i]` directly and skip lighting queries on non-qualifying squares, preserving stock splash flag consumption after cutaway accepts the square (1.4-2.1% of `MainThread` in the Dec 21 storm profiles). Offline checks: `tests/tilepass`, `tests/moddrawlists`, `tests/tilereplay`, `tests/ahrisim`.
6. **Checks before drawing (written, 22 December 2026).**
   - `ChunkTextureKeep.free` and `invalidate` now use a reusable game-thread lookup key instead of allocating a `Key`
     record on every off-screen chunk level check (0.47% of `MainThread` in `horde_3`).
   - `AhriPreDrawChecksPatch` (pinned both `FBORenderCell.checkTreeTranslucency` and `isTreeRenderedEveryFrame` on
     42.23) skips the dead per-square `square.getTree()` scan in `checkTreeTranslucency` (0.45% of `MainThread` in
     `horde_3`), which always returns `false` because `isTreeRenderedEveryFrame(IsoObject)` unconditionally returns
     `object instanceof IsoTree`. Offline check: `tests/ahrisim`.

Checks for 1 and 2: `tests/modelvalues`. Check for 4: `tests/shadowprep`. Checks for 5 and 6: `tests/tilepass`, `tests/framecapture`, `tests/ahrisim`.

Vehicles in Ahri Render (`AhriModelSubmission`) are implemented and verified offline in `tests/ahrimodel`.

## Step 4: simulation (written, 22 December 2026)

One step at a time, largest first, as "read and work out" on workers and "apply" in order. Random numbers, Lua events and
sounds stay in the apply half. Each step needs a check that the same world gives the same result.

- **`AhriSimPrep` + `AhriSimPrepPatch` (pinned 42.23):**
  1. **Crowd separation edge pre-warm (`MovingObjectUpdateSchedulerUpdateBucket.update(int)`):** Before the bucket loop
     runs (`IsoMovingObject.separate` was 1.24% of `MainThread` in `horde_3`, of which 0.40% was `CrowdEdgeMemo.blocked`
     misses), collects unique occupied squares with non-empty adjacent moving-object lists, evaluates read-only
     `IsoGridSquare.isBlockedTo` across `FrameWorkers.run`, and stores results into `CrowdEdgeMemo` on the game thread
     before stock `separate()` runs in original order.
  2. **Zombie vocal scan (`IsoCell.updateZombieVocals()`):** Snapshots non-deaf listener positions once on the game
     thread, scans `zombieList` across `FrameWorkers.run` for listener range, then calls the original
     `IsoZombie.updateVocalProperties()` in exact `zombieList` order. The pinned `SoundManager.isListenerInRange`
     hook uses the prepared result only during that call, preserving game and mod vocal logic. Conflicting vocal patches
     and an unavailable range hook use stock directly.
  3. **Near-vehicle fast filter (`IsoGameCharacter.getNearVehicle()`):** Skips 9-16 chunk lookups in O(1) when zero vehicles exist or a single unique match is found; falls back to stock chunk-order scan whenever 2+ vehicles are within 4 tiles so tie-breaking stays exact.
  4. **Farming plant fast lookup (`IsoGridSquare.getFarmingPlant()`):** Caches the `"farming"` `GlobalObjectSystem` by registry index and verifies its identity, including replacements at the same system count. Returns `null` in O(1) when zero crops exist.
  5. **Animal vocal list index (`IsoCell.ProcessObjects(Iterator)`):** Caches the ordered `IsoAnimal` subset of `IsoCell.objectList` keyed on `HashSet.modCount` (via `AnimalLosIndex.hashSetModCount`), avoiding per-tick scans over hundreds of zombies.
  6. **Dead-body rot/removal parallel filter (`IsoDeadBody.updateBodies()`):** Classifies human corpses read-only across `FrameWorkers.run` and applies stock rotting/removal/RNG strictly on the game thread in exact order only for corpses needing a transition (falling back to stock when any animal corpse is present).
     Both animal vocal and corpse preparation may fall back before application. Once application starts, any error reaches the game's original error handler without replaying completed side effects.
- Offline check: `tests/ahrisim` verifies bytecode hooks, stacking, pin rejection, and exact stock parity across all 6 passes.

## Step 5: overlap (opt-in pipeline written, 22 December 2026; awaiting live latency measurement)

`AhriFrameOverlap` + `AhriFrameOverlapPatch` (pinned `GameWindow.frameStep()V` on 42.23, opt-in via `-Dpzo.ahriOverlap=true` with composition or frame generation enabled) provides a double-buffered, zero-reference-retaining SoA `FrameSnapshot` and async `FrameWorkers` render-prep stage with explicit pre-render barriers, single-player-only enforcement, automatic stand-down on pause / split-screen / MP / `ModDrawLists` / heavy chunk handoff, and microsecond latency telemetry (`diagnosticJson()`). `AhriFrame` reuses worker projections when object identity and position still match, using live projections for changed objects or missing entries. Offline check: `tests/ahrioverlap`, including the production capture consumer. Live input latency, projection reuse rate, and net frame-time savings still need manual measurements before enabling by default.
