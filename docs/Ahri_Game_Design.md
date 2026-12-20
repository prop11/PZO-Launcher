# Ahri Game

Status: 18 December 2026. Steps 1 and 2 are written and pass their offline checks. Both have run in game since 20 December 2026, with no Ahri errors. What they gain against Ahri off is not measured yet.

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
3. **Keep what hasn't changed.** Not started. The draw plan already skips choosing what to draw. The 6.7% left is drawing
   each see-through tile, so this means replaying recorded draws, and that has to notice every fade, light, animation
   and mod hook that can change a tile. About 4 points at best. Wait for an in-game profile before starting.
4. **Moving objects on workers.** Shadows are 1.6%. The rest of the PZOE values can't just move: workers would read maps
   that the game thread is changing.
5. **The tile pass on workers,** joined in draw order between mod drawing points.
6. **Checks before drawing.** Newly visible chunks, trees and what's left of the lighting update.

Checks for 1 and 2: `tests/modelvalues`.

Each one lands with a draw list comparison against the game (`tests/tilepass`, `tests/framecapture`).

Vehicles in Ahri Render come after this.

## Step 4: simulation

One step at a time, largest first, as "read and work out" on workers and "apply" in order. Random numbers, Lua events and
sounds stay in the apply half. Each step needs a check that the same world gives the same result.

## Step 5: overlap

Draw one frame while the next simulates. Needs steps 3 and 4, plus a copy of everything the drawing half reads. It can add
input delay, so that gets measured first. Single player only to begin with.
