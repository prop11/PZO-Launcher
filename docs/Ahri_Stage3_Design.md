# Ahri step 3: world passes - design

Status: 3.0, 3.1, 3.2, 3.4 (owned 8-texture world sprite shader), 3.4b, 3.6 (shadows), 3.7 (visibility polygon), and unified GL state tracking (`AhriGlState`) built and offline-verified (22 December 2026); 3.1b, 3.3 and 3.5 dropped on profiling data.

Step 3 of the [Ahri plan](Ahri_Render_PZO.md) is for Ahri to own whole world passes on the render thread, not only how
their buffers are sent. This document says what to take over first, based on where the render thread actually spends
its time, and how to do it without breaking mods.

## Where the render thread spends its time

Source: the saved Dec 17 full-Ahri horde run (157 mods, 3440x1440, day and night storm, two zooms), 2,357 render-thread
samples. [Profile](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_materials_20261217/ahri_final_1/profile.jfr). Shares
include everything called from that point, so rows overlap.

| Share | What | Where |
| ---: | --- | --- |
| 89.7% | Replaying the frame's command list | `SpriteRenderer.postRender` |
| 67.2% | Non-sprite commands inside runs | `TextureDraw.run` |
| 30.1% | Character models | `ModelSlotRenderData.render` |
| 21.5% | Zombie models still drawn the stock way | `ZombieFramePalette.renderConsecutive` > `RenderCharacter` |
| 1.8% | Ahri's own model drawing | `AhriOpaqueMeshRenderer.draw` |
| 11.9% | `glUniform*` calls, all callers | |
| 11.4% | Sprite run building | `RingBuffer.add` |
| 7.4% | `ArrayList.add` in `prepareCurrentRun` (self time) | the run's op list |
| 10.0% | Chunk shader start | `ChunkRenderShader.startRenderThread` |
| 9.3% | PZOE's per-chunk uniform and texture binding | `PixelLight.chunkDraw` |
| 1.9% | PZOE character shadow mask update, per chunk | `CharShadows.bind` > `CharacterShadowMask.update` |
| 8.6% | Trees | `FBORenderTrees.renderTree` |
| 3.5% | of which buffer flushes | `VBORenderer.flush` |
| 3.5% | of which quad building | `renderTexture` |
| 2.5% | Shadows | `FBORenderShadows$Drawer` |
| 2.2% | Visibility polygon | `VisibilityPolygon2$Drawer` |

What this says:

- **The biggest item is already step 2.** That build drew zombies the stock way: 21.5% of the render thread. Today's
  zombie work moves them into Ahri. Checking that in game is worth more than anything below, and every number here
  should be measured again after it.
- **Sprites are not the bottleneck.** Run building is 11.4%. The sprite and VBO backends already cover the uploads.
- **Per-chunk binding is the largest world-pass cost.** PZOE sets around 30 uniforms and several textures for every
  chunk draw, although most of them only change once a frame.
- **Trees flush and switch GL state once per tree.**
- The 7.4% in `ArrayList.add` is self time in a call that should be cheap. It may be a sampling artifact. A
  microbenchmark should confirm it before any work is planned on it.

## Design

### The core idea: one state tracker, passes taken over one at a time

Ahri gets a render-thread GL state tracker: the bound program, the texture on each unit, and blend, depth and stencil
state. Uniforms are tracked per program. Passes that Ahri owns ask the tracker and skip calls that change nothing. Any
code Ahri doesn't own may change GL state behind its back: stock commands, mod drawers, other PZO patches. So at every
handover the tracker marks everything unknown.

The tracker never changes what is drawn. It only removes redundant calls inside a stretch of work that Ahri controls
end to end. That makes every phase testable as "same pixels, fewer calls".

The [Dec 17 uniform experiment](Ahri_Render_PZO.md) is a warning. A broad uniform cache on the model program cost 1%
lows. The tracker is per pass, with explicit handover points, and each pass needs its own A/B before it is turned on by
default.

### Phases

Every phase runs under the one Ahri Renderer toggle, and ships only after its in-game check. Every phase follows the model pass's rules:
- pinned method hashes, and stock drawing when they don't match;
- stand down when ZombieBuddy reshapes the target class, or when the 3D camera mod's own view is active;
- one failure turns that pass off for the session.

**3.0 Measure after step 2 (S, needs one in-game diagnostic run). Built 17 December 2026:** `AhriWorldStats`, installed only with `-Dpzo.ahriWorldDiagnostics=true`; logs per-frame averages to `pzo_engine.log` every 10 seconds and adds `ahri_world` to benchmark output. Offline check: `WorldStatsProbe` in `tests/ahrimodel`. Add counters to the Ahri diagnostics JSON:
- runs per frame, split by why each run started (texture, style, attribute array, op boundary);
- chunk draws per frame, and how many program switches happen between them;
- trees per frame, and how many flush.

Re-read the render-thread profile from the step 2 build. Which of 3.1 to 3.3 comes first depends on this.

**3.1 Chunk pass binding. Built 17 December 2026, untested in game.** What was built is simpler than the split
below. When Ahri's chunk backend keeps the program bound from one chunk into the next adjacent one, it calls the new
`Extension.ahriChunkKept(program)`. The next `PixelLight.chunkDraw` then skips its frame part (`frameBinds`, shore
map, `playerBinds`) if the program, player and light ring match the last full bind, and redoes only the per-chunk
values: `PZOChunkA/B/C`, lit flag, baked normals, character shadows, light beams, weather ground, flash bursts. The
sprite flush only touches units 0 to 2, so PZOE's units 3 to 16 survive between adjacent chunks. `chunkDraw` was 8.4%
of the render thread in `ahri_bodies_1`, at about 91 chunks a frame with 0 program switches. Older PZOE ignores the
call. Offline check: `ChunkKeptProbe` links the real PZOE-patched chunk shader and compares every uniform and units
0 to 16 after a kept chunk against a full bind (a deliberately broken per-chunk value fails it).

Original design, kept for 3.1b: split PZOE's `PixelLight.chunkDraw` into two parts:
- `frameBind(program)`: frame-constant uniforms and textures (wind, sun, atmosphere, light texture, weather), set once
  per program per frame;
- `chunkBind(program, chunk)`: only what changes per chunk (`PZOChunkA/B/C` and the chunk's own textures).

Ahri's chunk backend calls `frameBind` again only after a handover. That means a program switch, a stock command
between chunks, or a new frame. `CharacterShadowMask.update` moves to once per frame where its inputs allow it. This
needs a new `Extension` contract between the engine and PZOE, since PZOE lives in its own jar.

Offline test: a hidden-window harness like `tests/ahrimodel`. It draws chunk quads with the PZOE-patched chunk shader,
binding every chunk the old way, then the split way, and compares pixels and depth across program switches and stock
commands in between.

**3.1b: dropped 18 December 2026, replaced by a smaller fix.** In `ahri_passes_1` the frame-wide part this would move
into a buffer is 2 of 3,221 render-thread samples, because 3.1 already skips it on kept chunks. The per-chunk part was
the rest: inside a kept run, `ChunkNormals.bind`, `WeatherGround.upload` and the character shadow sampler now only send
what changed. `ChunkKeptProbe` gives its chunks baked normals and weather marks and checks runs of 11 kept chunks.

Original idea for 3.1b: Idea from Filament, which keeps per-frame and per-object
values in uniform blocks instead of setting them one by one. Once `frameBind` exists, its values go into one uniform
buffer per frame: a `layout(std140) uniform PZOFrame` block added by the same shader patch, written once a frame and
bound to a fixed slot. `frameBind` then becomes one buffer bind, even after a handover. `glUniform*` calls were 11.9% of
the render thread. Older PZOE, or a program without the block, keeps 3.1's per-program uniforms.

Offline test: the chunk harness again, block against plain uniforms, same pixels.

**3.2 Tree batching. Built 17 December 2026, untested in game.** `AhriTreeBatch` + `AhriTreeBatchPatch`
(new Ahri pass `AHRI_TREE_BATCHING`, under the one toggle; pinned `render()V` and `renderTree` on 42.23, stock
elsewhere). The VBO runs read the matrix stack top when they start, so each batched tree records its model-view as a
VBORenderer push command before its runs and a pop after; a stencil or fading tree closes the group before it changes
any state. `VBORenderer.reserve(16)` at each tree start means a full buffer only ever flushes between trees. Trees were
8.3% of the render thread, 4.1% of it the per-tree flush. Offline check: `TreeBatchProbe` (hook placement, verifier,
pin rejection, and pixels through the game's `vboRenderer_PositionColor` shader against a flush per tree, across a
full 4 KB buffer and blend changes; both a missing matrix command and a missing group close fail it).

Original design: Consecutive trees with the same GL state (no stencil, no transparency, same blend) go into
one buffer flush instead of one or three each. Order is kept, so blending and depth stay identical. Trees with stencil
or transparency keep the stock per-tree path.

Offline test: replay a recorded list of trees both ways into a depth and stencil target, and compare.

**3.3 Sprite run building: dropped 18 December 2026.** `ahri_bodies_1` puts `ArrayList.add` at 0.09% of the
render thread. The counters show 1661 runs a frame for 410 quads, and 1629 of those breaks are GL commands in the stream
(StartShader 542, glDepthMask 443, glDepthFunc 308 a frame). `GLState` already drops repeated values, so these are real
state changes and a run has to end at each one. Per-run sprite cost (bind, draw, matrix) is about 4%; most of the run
time is the commands themselves.

Original design:  If the `ArrayList.add` cost is real, the op list per run gets a
preallocated array, and run state checks compare a small key instead of five fields. This is the same run structure
with the same boundaries, so the existing sprite quad tests apply. It is only worth doing if 3.0 confirms the cost.

**3.4 Own the world sprite program. Built 22 December 2026, offline-verified.** `AhriSpriteShader` + `AhriSpriteShaderPatch` (under `AHRI_SPRITE_SHADER` / the one Ahri Renderer toggle; pinned `SpriteRenderer$RingBuffer.render()V` on 42.23, stacking cleanly after `SpriteOpenGLBackend`, `AhriHeldBatch` and `AhriWorldStats`). Merges consecutive plain `DefaultShader` sprite runs that differ only in `texture0` (up to 8 texture units) and/or per-vertex `z`/`chunkDepth` into a single GLSL 330 draw call using a 4-buffer orphaned VAO/VBO/IBO ring (no persistent mapping, safe for Intel iGPU #94), stands down if `default.vert`/`default.frag` is patched by any mod, and restores full GL state and `RingBuffer` restore flags on exit or failure. Unified GL state tracking (`AhriGlState`) deduplicates redundant program, VAO, active texture unit, texture2D, depth, and blend calls across `AhriSpriteShader`, `AhriShadowBatch`, `AhriVisPoly`, `AhriTreeBatch`, and `WeatherTileBatcher` with explicit handover `invalidate()` barriers. Offline check: `SpriteShaderProbe` in `tests/ahrimodel`.
The merger also checks the linked stock shader source, restores every touched texture and sampler binding, and releases its GL resources when the display context is destroyed. Live mod shader switching and the net cost of binding preservation still need in-game checks.
Original design: Ahri would link a copy of the world sprite program, as with models, with depth per vertex and texture arrays for the sprite atlas pages.




**3.4b Batches across characters. Built 18 December 2026, untested in game.** Zombies follow each other in the sprite
ring with only a camera command in between. `AhriHeldBatchPatch` tells the model pass what each run holds before it
replays, and the pass keeps one batch open from one plain zombie to the next: one attribute push, one program setup and
one state restore for the group. Outlines, textures still baking, meshes Ahri can't draw, other characters, vehicles
and every other command end the batch first. `-Dpzo.ahriHeldBatch=false` goes back to a batch per character. Offline
check: `HeldProbe` draws real slots through the patched `render()` both ways and compares color, depth and the GL state
left behind.

Offline timing of 250 zombies with 4 meshes each (synthetic, not FPS; a real scene has about 55), drawing calls per
frame: game-style calls 1.97 ms, the build benchmarked that morning 1.57 ms, mapped palettes and one batch per
character 0.88 ms, one batch over all of them about 0.49 ms. Sorting that batch by program would take GPU time from
1.05 to 0.87 ms, but changes the blend order of see-through texels, so 3.5 has to leave those meshes out.

**3.5: dropped 18 December 2026.** 72% of character draws have see-through texels and must keep their order. Sorting
the rest is worth about 0.01 ms a frame at the roughly 55 characters of a real scene. Original design:

**3.5 Sorted model draws (M).** Also from Filament: each draw gets a packed sort key (program, then textures and
material, then front to back) and the list is sorted before it is drawn. This only applies inside Ahri's opaque model
batch, where order between models doesn't change the image because depth decides. Fewer program and texture switches,
and front-to-back order lets the depth test reject hidden pixels early. Fades, translucent parts and anything drawn by
stock or a mod keep their order. Today a batch flushes on every program change, so sorting first needs the batch to
span more than one slot, which 3.0's counters will show is worth it or not.

Offline test: `tests/ahrimodel`, a shuffled batch of mixed programs draws the same pixels as the ordered one, with
fewer program switches counted.

**3.6 Ground shadow batching. Built 22 December 2026, offline-verified.** `AhriShadowBatch` + `AhriShadowBatchPatch`
(under `AHRI_SHADOW_BATCHING` / the one Ahri Renderer toggle; pinned `FBORenderShadows.render(ArrayList)` on 42.23).
Batches consecutive same-texture ground shadows into one base model-view matrix and one `VBORenderer` run per texture
group, transforming flat and X/Y/XY-sloped shadow vertices identically to stock and removing per-shadow dead
`VertexBufferObject.getDepthValueAt(0,0,0)` calls and matrix stack churn. Offline check: `ShadowBatchProbe` in
`tests/ahrimodel` (hook verify, pin rejection, 120 mixed flat/sloped shadows across 3 texture runs vs stock).

**3.7 Visibility polygon VAO ring. Built 22 December 2026, offline-verified.** `AhriVisPoly` + `AhriVisPolyPatch`
(under `AHRI_VISPOLY` / the one Ahri Renderer toggle; pinned `VisibilityPolygon2$Drawer$PolygonData.draw()` on 42.23).
Streams visibility polygon chunks through a 4-buffer orphaned VBO/VAO ring (no persistent mapping, safe for Intel iGPU
#94) and restores VAO/VBO bindings to 0. The ring belongs to its context and is released on failure or display destruction.
Offline check: `VisPolyProbe` in `tests/ahrimodel` (hook verify, pin rejection, 6-chunk multi-draw color, depth and GL binding
parity vs stock, and GL object release/recreation).

**Remaining Stage 3 items:** Weather (`WeatherTileBatcher`) and puddles (`ResidentPuddles`, `PuddleFrameCache`,
`PuddleRedraw`) already have dedicated passes in PZO; Stage 4 composition (`AhriComposition`) and Stage 5 frame
generation (`AhriInterpolator`, `AhriFramePacer`, `AhriFrameCap`) are implemented and offline-verified in
`tests/ahriframes` (pending live in-game check with user approval).
(composition and frame generation) start only after the world passes are owned.

Visual additions that build on Ahri (character materials, more lights on models) are planned on the PZOE side:
[PZOE Ahri looks plan](/C:/Users/alexw/Documents/Modding/PZOE_Ahri_Looks_PLAN.md). Each of them needs Ahri turned on.

### What stays stock

- UI drawing (`stateUi`). Mods draw most of it, and it is cheap.
- Mod drawers and anything run through `ModDrawLists`. These are always handover points.
- Render-to-texture and card targets, and any pass with a shader Ahri doesn't recognise.

## How it gets verified

| Phase | Offline (no game) | In game (your OK each time) |
| --- | --- | --- |
| 3.0 | counter unit tests | one diagnostic run: counters and a profile, no FPS comparison |
| 3.1 | chunk harness: same pixels and depth, call count drops | screenshots look the same; chunk binding time in the profile |
| 3.1b | chunk harness: uniform block against plain uniforms | same as 3.1 |
| 3.2 | tree replay: same pixels, depth and stencil | trees, cutaway and fading look the same |
| 3.3 | sprite quad tests, run boundary tests | none beyond the usual |
| 3.5 | shuffled model batch: same pixels, fewer switches | zombies, players and items look the same |

Benchmarks only with your permission, as before.

## Decisions (17 December 2026)

1. **PZOE contract change for 3.1: approved.** Splitting `chunkDraw` ships a new PZOE.jar alongside the engine. Older
   PZOE without the split keeps today's binding.
2. **Order: approved.** The in-game step 2 check first, then 3.0, 3.1 and 3.2. 3.3 and 3.4 wait for data.
3. **One toggle.** The Ahri Renderer card turns the whole renderer on or off, every world pass included. No pass gets
   its own visible toggle. Frame Generation is the only separate control. Passes that fail their in-game check stay
   out of the build instead of hiding behind a toggle; launch properties remain for testing.
