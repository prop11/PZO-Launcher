# Ahri Renderer for PZO

Status as of 22 December 2026

Ahri is PZO's OpenGL renderer for Project Zomboid Build 42. The goal is for Ahri to own render queues, shaders, GPU resource lifetimes and draw submission. Zomboid supplies the world and model data. Compatibility adapters expose the material inputs and ordering that mods depend on. Individual draws can still use the stock renderer where Ahri lacks support for their render state, shader or mod hooks.

Ahri is on by default since 19 December 2026. The **Graphics > Ahri Renderer** card turns it off on the next launch. Frame generation is a row on that card since 5.5, off by default. The older marked-copy presentation probe only runs with the `-pzo_frame_present_probe` launch flag.

## Implemented work

| Area | What Ahri owns | Verification and scope |
| --- | --- | --- |
| Sprite submission | 256 KiB staging batches and OpenGL vertex and index uploads | The same draw order and callback sequence produced identical pixels in a standalone OpenGL test. On the real modpack, this was the main observed FPS gain. [Sprite backend](../src/com/pzoptimizer/SpriteOpenGLBackend.java) |
| Cached world chunks | Reuses the same shader binding across adjacent compatible chunk commands | The game still supplies all per-chunk depth, textures and shader callbacks. The activation check caught two integration issues, and both corrected full-Ahri runs exercised the chunk path with PZO Enhancements loaded. [Chunk backend](../src/com/pzoptimizer/ChunkOpenGLBackend.java) |
| Shared VBO queue | Uses array draws when a batch's indices are sequential, skipping the index upload | Trees, shadows and weather use this queue. Mixed layouts, strip continuation, nonsequential indices and primitive restart matched the indexed path offline. [VBO submission](../src/com/pzoptimizer/AhriVboSubmission.java) |
| Sprite packing | Writes vertex and index data into Ahri's native staging buffers | Verified bytes, cursors and draw runs against the game on 280,762 sprites per writer, including heap, unaligned and opposite-byte-order fallbacks. Performance remains unmeasured. [Sprite packer](../src/com/pzoptimizer/AhriSpritePacker.java) |
| Shader uniform lookup | Publishes a lookup table for the linked program's live uniform objects | Standalone OpenGL checks covered name collisions, writes, shader reloads, removed uniforms and changed types. Performance remains unmeasured. [Uniform table](../src/com/pzoptimizer/AhriShaderUniformTable.java) |
| Static character meshes | Owns the eligible draw queue, GLSL program, VAO and draw calls. It reuses model asset buffers and textures, handles texture cutouts, partial alpha and character-slot fades, and translates up to five character effect lights into shader inputs. | Supported draws use the checked static basic-effect shader variant and OpenGL 4.5. Ahri preserves list order and flushes before stock draws. Unsupported shader changes and special targets use the stock path. Offline tests covered alpha blending, cutout depth, draw order, tint, state restoration, and effect light directions and colors against Build 42's uniforms. [Model pass](../src/com/pzoptimizer/AhriOpaqueModelPass.java) [Light inputs](../src/com/pzoptimizer/AhriModelLighting.java) [OpenGL submission](../src/com/pzoptimizer/AhriOpaqueMeshRenderer.java) |
| Vehicles, character previews, mannequins, corpse images | Owns submission: each shader value and texture is sent only when it changes between parts. The game sets up the vertices, because own vertex arrays gave a player flat cars and spiky corpses. Keeps the game's shader programs, so vehicle shader mods and PZO Enhancements apply as before. Checked offline only, not yet run in game. |
| Skinned character meshes | Binds bone indices and weights in the game's own attribute layout, uploads the game's bone matrix palette, and computes weighted poses and normals. It can reuse a completed character or item texture composite. With PZO Enhancements, skinned meshes use a copy of the PZOE-patched skinned program, the same way static meshes do. | Zombies are included. With PZO's zombie frame palettes on, a zombie's bones come from the same frame palette pages and baked clips the stock path uses. Ahri sets the palette base and blend on its PZOE copy, so baked poses never fall back to a CPU palette. Without PZO Enhancements, zombie skinned meshes use a copy of the game's own palette-rewritten program for the same reason. Unknown skinned shader patches, dirty composites and unsupported palettes use the stock path. Offline, color and depth matched the Build 42 shader for a two-bone mesh, and matched the PZOE-patched game program exactly for wet and dry materials, with and without the zombie palette rewrite. Zombie draws from a live frame palette page and from a baked clip matched the same bones uploaded as a plain palette, and the storage binding was restored. Mixed rigid and skinned draws kept their state. In-game activation and performance are unverified. [Model routing and palette checks](../src/com/pzoptimizer/AhriOpaqueModelPass.java) [Skinning shader and submission](../src/com/pzoptimizer/AhriOpaqueMeshRenderer.java) |
| PZO Enhancements model adapter | Compiles fresh shader objects from the live patched sources, links them into its own program, and reuses PZOE's per-model uniform and light texture upload. Ahri supplies the camera, material, lighting and draw submission. The static and skinned copies are kept linked side by side, so a slot that alternates between them does not relink. | The offline rig linked the live Lua definitions with 27 applied static model patches and verified wet and dry draws. Exact stock light-slot indices (0..4) are preserved so `pzoWetChar` sheen on `Light0Direction` matches stock in storms (`AdapterProbe.checkWetLightSlotParity`). Mixed static + copied-program character slots are verified offline against stock in `HeldProbe`. [PZOE adapter](../src/com/pzoptimizer/AhriPzoeModelProgram.java) |
| Ground shadows | Batches consecutive same-texture ground shadows into one base model-view matrix and shared `VBORenderer` runs, preserving flat and X/Y/XY-sloped transforms and skipping dead `VertexBufferObject.getDepthValueAt` queries. | Pinned `FBORenderShadows.render(ArrayList)` on 42.23 with stock fallback. Offline check `ShadowBatchProbe` verifies 120 mixed flat/sloped shadows across 3 texture runs against stock color, depth, matrix stacks and GL state. [Shadow batch](../src/com/pzoptimizer/AhriShadowBatch.java) |
| Visibility polygon | Streams visibility polygon chunks through a 4-buffer orphaned VBO/VAO ring (no persistent mapping, safe for Intel iGPU #94) and restores VAO/VBO bindings to 0. | Pinned `VisibilityPolygon2$Drawer$PolygonData.draw()` on 42.23 with stock fallback. Offline check `VisPolyProbe` verifies multi-chunk color, depth and GL bindings against stock. [VisPoly](../src/com/pzoptimizer/AhriVisPoly.java) |
| Owned world sprite shader and GL state tracker | `AhriSpriteShader` merges consecutive plain `DefaultShader` runs across up to 8 texture units with per-vertex depth through a 4-buffer orphaned VAO/VBO/IBO ring; `AhriGlState` deduplicates redundant GL calls across Ahri world passes with explicit handover `invalidate()` barriers. | Pinned `SpriteRenderer$RingBuffer.render()V` on 42.23, stands down when `default.vert`/`default.frag` is patched. Offline check `SpriteShaderProbe` verifies 4-way bytecode stacking, pin rejection, 10-run/6-texture pixel & depth parity, and state deduplication. [Sprite shader](../src/com/pzoptimizer/AhriSpriteShader.java) [GL state](../src/com/pzoptimizer/AhriGlState.java) |
| Stage 5 frame generation | `AhriInterpolator` uses `GL_R16I` motion maps supporting up to 1024 simultaneous tracked movers (`PER_TILE = 31`, `RIGID = 64`) and isotropic ring-averaged `AHEAD` disocclusion infill to avoid dense-crowd edge specks. | Offline check `tests/ahriframes` (`FrameGenCheck.denseCrowdCapacity` verifies 320 simultaneous movers with 0 tracking errors alongside compatibility and quality checks). [Interpolator](../src/com/pzoptimizer/AhriInterpolator.java) |
| Render-thread hot-path trims | `ZombieFramePalette` copies direct native-order bone matrices into mapped pages via `MemoryUtil.memCopy` (avoiding Java 25 `ScopedMemoryAccess` / `MemorySessionImpl.checkValidStateRaw` overhead); `AhriOpaqueModelPass` omits dead `Model.modelDrawCounts` updates on non-debug non-instanced Ahri draws. | Verified offline in `tests/ahrimodel` (`ZombieProbe`, `HeldProbe`, `OpaqueProbe`) and `tests/drawcounts`. |
| Presentation probe | Copies the completed frame into GPU storage and schedules an extra swap | The legacy diagnostic flag still works. The renderer and nested setting were deployed locally and checked on the bundled Java runtime. The current probe presents a marked copy. [Presentation](../src/com/pzoptimizer/AhriFramePresentation.java) |

## Robustness

- If the last session drew with Ahri and died in the graphics driver, or inside one of Ahri's own native calls, Ahri's drawing half stays off and the game draws its own way. Ahri Game stays on. The card and the crash window say so. After a crash through a null pointer (Windows record: module unknown, offset 0x0) it lasts until the player switches the card off and on, through updates too. Otherwise it lasts until PZO is updated or the player switches the card off and on. [Crash guard](../src/com/pzoptimizer/AhriCrashGuard.java), checked by `tests/ahrigame`. On an NVIDIA T400, turning Threaded optimization off in NVIDIA Control Panel stopped that crash, so the crash window and the report suggest it. PZO doesn't ask the Windows driver for threaded optimization any more.
- Intel integrated graphics never get persistently mapped buffers (issue #94), zombie palette pages included.

- An error in Ahri's own model code turns the model pass off for the rest of the session and logs it once. Draws already queued for that slot are lost for one frame. Every later model draws through the stock path, and errors from the game's own draw calls still reach the game unchanged.
- Model draws come from a per-slot pool instead of one new object per mesh. The pool keeps no game textures, mesh data or palettes alive between slots.

## Offline checks

`tests/ahrimodel/run.py` builds the engine and PZOE from source into a temporary folder, applies the model queue hook with a test agent, and runs every model check in a hidden OpenGL window. The game is never started. It covers static, faded and skinned draws against the Build 42 shaders, the PZOE adapter with the live PZOE Lua for static and skinned meshes, zombie frame palettes and baked clips, GL state restoration, draw pooling and error containment.

```
python tests/ahrimodel/run.py --game "<PZ install>" --jdk "<JDK>" --pzoe-lua "<PZOEnhancements>/42/media/lua"
```

## Saved modpack benchmarks

### December 17 character-slot fades

Ahri now draws supported static meshes when the character slot fades. Its shader applies the same slot opacity to RGB and alpha and retains the stock cutoff, blending, depth behavior, and draw order. The PZOE program receives the same opacity. Offline OpenGL tests covered partially faded draws, pixels that cross the alpha cutoff, opaque draws following faded draws, and color and depth hashes for the existing opaque path.

One fade-only run of the 157-mod horde benchmark submitted 1,179,518 static mesh draws through the PZOE adapter, including 107,600 draws in faded slots. The reference is a fresh run of the previous Ahri build using the same starting tile and settings, with frame generation disabled.

| Scenario | Previous Ahri FPS | Fade build FPS | Previous 1% low | Fade build 1% low | Submit ms, previous to fade |
| --- | ---: | ---: | ---: | ---: | ---: |
| Day, 1x | 424.9 | 425.8 | 49.7 | 53.0 | 1.368 to 1.381 |
| Day, 2x | 289.3 | 292.3 | 75.7 | 77.7 | 2.555 to 2.579 |
| Night storm, 1x | 329.8 | 330.4 | 114.4 | 117.3 | 1.421 to 1.420 |
| Night storm, 2x | 230.2 | 233.0 | 78.2 | 83.0 | 2.923 to 2.897 |

Average FPS changed by +0.2% to +1.2%. One run of each build verifies the expanded coverage. The small FPS differences are within the observed run-to-run variation. [Fade run](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_model_fades_20261217/ahri_fades_clean_1/results.json) | [Comparison](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_model_fades_20261217/comparison.json) | [Offline fade checks](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_model_fades_20261217/checks/fade.log)

### December 17 model uniform experiment

The broad uniform cache reused unchanged camera, light, and material values across draws on Ahri's PZOE program. Two runs averaged 389.9 FPS at day 1x and 286.3 FPS at day 2x. A fresh run of the previous build at the same starting tile measured 424.9 and 289.3 FPS. The storm results were close, and the cache reduced the day 1x 1% low from 49.7 to 28.9. The experiment was reverted. [Uniform experiment results](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_model_uniforms_20261217/comparison.json) | [Fresh reference](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_model_uniforms_20261217/ahri_reference_1/results.json)

### December 17 build with the static model pass and PZOE adapter

Two Ahri-enabled launches used the saved 157-mod Build 42.23 benchmark world at 3440x1440, FSR 77%, and uncapped rendering. Each launch covered a 40-tile square route at 8 tiles per second, with 1x and 2x zoom in clear daylight and the night storm. Frame generation was disabled. Results are means of two launches per configuration. The saved December 16 Ahri-off runs started one tile farther west and one tile farther north than the December 17 runs.

| Scenario | Ahri off avg FPS | Latest Ahri avg FPS | Change | Ahri off 1% low | Latest Ahri 1% low | Submit ms, off to latest |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Day, 1x | 401.3 | 443.5 | +10.5% | 34.0 | 47.0 | 1.607 to 1.331 |
| Day, 2x | 286.5 | 300.8 | +5.0% | 76.3 | 79.2 | 2.841 to 2.550 |
| Night storm, 1x | 318.2 | 336.6 | +5.8% | 111.8 | 115.8 | 1.591 to 1.404 |
| Night storm, 2x | 224.8 | 234.9 | +4.5% | 79.4 | 76.9 | 3.159 to 2.929 |

Render-thread submission time fell 7.3% to 17.2% against Ahri off and 3.7% to 10.1% against the earlier full-Ahri build. Average FPS was 0.2% to 0.9% above the earlier full-Ahri build. The night-storm 2x 1% low fell 3.1% versus Ahri off. The benchmark screenshots show the player death overlay in both the saved baseline and the new runs. These figures describe the horde workload as captured, and the new work was measured together.

Ahri submitted 942,567 and 1,305,996 static mesh draws across the two launches, all through the PZOE material program with alpha-channel textures. Those are whole-session counts including warm-up and screenshots. Runtime logs also confirmed sprite, chunk, and VBO submission, and JFR sampled the custom sprite packer and uniform lookups. The two completed runs had no Ahri shader link failures or uncaught crashes. Day and night screenshots were visually inspected, and material-level pixel parity remains an offline check.

Earlier verification launches exposed a conflict with the ordered zombie palette, an overbroad Java mod guard, and a driver link failure when sharing shader objects with the game. The final build preserves palette rendering, retains fallback for unverified Java entrypoints, and compiles new shader objects for Ahri. Those preliminary runs are outside the comparison above.

[Comparison and coverage counts](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_materials_20261217/comparison.json) | [Run 1](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_materials_20261217/ahri_final_1/results.json) | [Run 2](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_materials_20261217/ahri_final_2/results.json)

### December 16 sprite, chunk, and VBO build

The December 16 runs used the same 157-mod Build 42 save, 3440x1440 output, FSR at 77%, uncapped rendering, and matching day and night-storm routes at 1x and 2x zoom. The machine used a Ryzen 7 7800X3D and Radeon RX 7900 XTX. Each column is the mean of two launches. PZO's existing persistent sprite buffers were active with Ahri off. The full-Ahri comparison reused the earlier off and sprite-only runs.

| Scenario | Ahri off avg FPS | Sprite-only avg FPS | Full Ahri avg FPS | Ahri off 1% low | Sprite-only 1% low | Full Ahri 1% low |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Day, 1x | 401.3 | 442.1 | 442.4 | 34.0 | 47.6 | 49.5 |
| Day, 2x | 286.5 | 305.2 | 298.0 | 76.4 | 79.8 | 79.4 |
| Night storm, 1x | 318.3 | 338.4 | 333.4 | 111.9 | 114.7 | 118.0 |
| Night storm, 2x | 224.8 | 234.8 | 233.1 | 79.4 | 81.1 | 82.0 |

In those runs, full Ahri meant the sprite, chunk and VBO submission paths. Average FPS was 3.7% to 10.2% higher than Ahri off. Relative to the saved sprite-only runs, render-thread submission fell 2.0% to 3.3% in all four scenarios. Average FPS moved between -2.3% and +0.1%. Differences from a historical comparison include run-to-run variation. The table predates the native sprite packer, uniform table and Ahri-owned opaque model pass.

[Saved off and sprite-only results](/C:/Users/alexw/Zomboid/pzo_bench/perf_sprite_opengl_20261216/summary.json) and [full-Ahri results](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_20261216/summary.json). The run directories contain individual results, startup logs, screenshots and JFR profiles.

### December 18 run with every pass on

One launch with the 157-mod pack (`perf_ahri_stage3_20261218/ahri_passes_1`). No Ahri errors, and 7,630,215 of
7,630,671 character draws went through Ahri. Average FPS / 1% low: day zoom 1 425.5/49.1, day zoom 2 280.3/74.6, storm
zoom 1 311.3/107.9, storm zoom 2 216.6/77.9. That is about 5-8% below the runs with stock character drawing, but those
were separate launches and every main-thread function was also about 7% slower, so it doesn't show what Ahri costs. The
benchmark can now turn Ahri's character drawing off for single plan segments, so one launch can compare both.
The changes made after this run (mapped palettes, held batches, mapped eye adaptation readback) are not measured in game.

### December 20 comparison inside one launch

`perf_ahri_stage3_20261218/ahri_ab_1`: one launch, 157 mods, each kind of segment twice in mirrored order. Stock means
the game's character drawing plus the older streamed bone upload, with the rest of Ahri and PZO still on.

| Scenario | Stock characters | Batch per character | Full Ahri | Full Ahri against stock |
| --- | ---: | ---: | ---: | ---: |
| Day, 1x | 493 | 540 | 553 (one segment) | +12% |
| Day, 2x | 310 | 387 | 402 | +29% |
| Night storm, 1x | 343 | 364 | 369 | +7% |
| Night storm, 2x | 250 | 291 | 294 | +17% |

The first Ahri day 1x segment is left out: it had the first-launch freezes below. 35,822,870 of 35,823,306 character
draws went through Ahri. A comparison with the whole Ahri card off is still to do.

### December 20 first-launch freezes

On a launch where the shaders were new to AMD's driver, the first 35 seconds of play had 8 to 9 seconds of freezes. The
driver finishes a program at its first draw, and again for each new mix of vertex layout (stride, offsets, arrays left
on), alpha test, blending on or off, colour mask and target format. The PZOE-patched character shader takes about half a
second per mix. `ShaderVariantsAhead` now draws one empty triangle per known mix on the loading screen, and Ahri's copies
are linked there too and kept in the shader cache. A simulated first launch then had three hitches of 105 to 132 ms in
play, for about 11 seconds more loading. The next normal launch still spent 2.3 seconds on it; later ones are not
measured. Off: `-Dpzo.shaderVariants=false`.

To repeat it: `-Dpzo.coldShaders=<new number>` makes every shader new to the driver and writes nothing to the cache.
`-Dpzo.coldShaderTrace=true` also logs which program and state each wait belongs to (very slow).
`tests/ahrimodel/run.py --java-opt=-Dpzo.variants=true` times the state changes offline. Only checked on an RX 7900 XTX.

### December 21 Ahri on and off

RX 7900 XTX, Ryzen 7 7800X3D, 3440x1440, FSR 77%, save pzo-bench-pzoe, zombies attacking, square 40 tiles at 8 tiles/s.
Two launches per side in the order on, off, off, on; both values are shown. Off is `-Dpzo.ahriRenderer=false`, which also
turns the Ahri Game half off; the rest of PZO stays on. An earlier pair was thrown out because the character died in it.

| Scene | Zoom | On, average FPS | Off, average FPS | Change | On, 1% low | Off, 1% low |
|---|---|---|---|---|---|---|
| Day | 1.0 | 518, 522 | 421, 388 | +29% | 112, 122 | 100, 89 |
| Day | 2.0 | 378, 376 | 259, 247 | +49% | 83, 75 | 61, 61 |
| Storm | 1.0 | 353, 351 | 315, 302 | +14% | 111, 118 | 85, 66 |
| Storm | 2.0 | 287, 286 | 172, 164 | +71% | 92, 94 | 56, 53 |

One machine, so other hardware can gain more or less.

## Other measurements

- In an early standalone OpenGL test, 4,750 sprite commands and callbacks produced identical pixels and order. Ahri used 3 buffer batches versus 11 with stock. Median time was 0.36-0.38 ms for Ahri, 0.47-0.49 ms for stock, and 0.73-0.74 ms for PZO persistent buffers. These are synthetic timings.
- In the saved full-Ahri render-thread profile, character model rendering appeared in about 26% of the sampled stacks. The existing sprite quad writer accounted for about 7% of self samples. These were the targets for the later offline work. [Render-thread profile](/C:/Users/alexw/Zomboid/pzo_bench/perf_ahri_20261216/ahri_full_1/profile.jfr)
- The December 15 presentation experiment capped real frames at 60 FPS on a 120 Hz desktop. PresentMon recorded 119.28-120.00 displayed frames per second with no drops in the marked-copy runs. Display intervals had 6.51-6.72 ms medians and 18.13-18.27 ms p99s. That experiment established that the extra swap reached the display. Current midpoint pacing and true interpolation still need display-side validation. [Presentation experiment](/C:/Users/alexw/Zomboid/pzo_bench/frame-present-20261215/fsr-present-probe-fixed/results.json)

## Groundwork for frame generation

Only with `-Dpzo.ahriComposition=true`. There is no card and normal play has none of it.

- `AhriComposition` keeps the last three finished world images and draws the cursor, text and UI into a layer of their own,
  laid over right before the swap. Paused comparison on December 21 (3440x1440, RX 7900 XTX, day and storm, zoom 1 and 2):
  at most 2 of 255 levels from the game's own picture. The one exception was the death screen text, which was sliding.
- The next frame's UI pass draws without picking a shader. Whatever runs before the swap has to leave the game's default
  shader bound, or the UI comes out empty.
- Cost, one launch switching back and forth: 0.06 to 0.1 ms a frame, 2 to 3.5% at 270 to 480 FPS.
- `AhriFrame` records the camera and every character and vehicle per frame.
- `AhriInterpolator` makes the image between two real ones, for each player's view in split screen. `tests/ahriframes`
  leaves out real frames and compares. Capture frames with `fgcapture=24 smooth=1` in a benchmark run.

Horde scene, one capture each, PSNR in dB (higher is closer to the real frame). The gap is the time from the made frame to
each real neighbour.

| Scene | Zoom | Gap | Made | Camera motion only | Previous frame | Both averaged | GPU ms |
|---|---|---|---|---|---|---|---|
| Day | 1 | 34 ms | 31.2 | 30.9 | 18.1 | 19.8 | 0.62 |
| Day | 2 | 44 ms | 32.9 | 32.7 | 20.0 | 21.9 | 0.40 |
| Storm | 1 | 38 ms | 42.3 | 41.7 | 37.2 | 41.0 | 0.75 |
| Storm | 2 | 51 ms | 47.6 | 46.9 | 42.3 | 44.2 | 0.37 |

Nearly all of the gain comes from the camera motion. Following characters adds 0.2 to 0.7 dB here. With about 10 ms gaps it
adds nothing by day. PSNR favours soft pictures, so this is no judgement on how it looks in motion.

Known gaps: vehicles and split screen are only checked on made up scenes, rain and fog move with
neither camera nor characters, and at most 254 movers are followed.

### Frame generation in the game loop

Off by default, switched by the Frame generation row on the Ahri card (`JVM_AhriFrameGen`, next launch) or `-Dpzo.ahriFrameGeneration=true`. Written on December 21, checked offline only, never run in the game.

- The real frame goes out the moment it is done. The made one follows about half a frame later: the same image, with camera,
  characters and vehicles moved to where they are by then.
- `IngameState.renderInternal` hands over the next frame's positions before drawing it (`nextFrame`). If the game is not that
  far yet, everything keeps moving as before (`guessed` in the benchmark output).
- If the next real frame is ready first, the made one is dropped, so real frames never wait for made ones. In simulated frame
  times real frames reach the screen 0.00 to 0.03 ms later on average.
- The game reads input once per loop after the swap. That now happens before the wait, at the same moment as without this.
- An earlier version showed the made image first and held the real one back. That cost up to half a frame of input delay.
- `AhriFramePacer` waits only while the render thread would have been idle, and switches off with a log line
  (`[Ahri] Frame generation: ...`) when there is too little of that. Also off when paused, after a camera jump, under 15 FPS,
  and when the monitor already shows a real frame each refresh. Up to two made frames follow a real one.
- Without vsync the made frames split the time to the next real frame evenly. With vsync only a refresh that no real frame
  reaches gets one, and one a second is left out so nothing stays queued in the driver. `WindowsRefresh` asks Windows when
  refreshes begin. Elsewhere a swap that had to wait tells.
- `AhriFrameCap` limits real FPS while it runs: about half the refresh rate from 100 Hz up. Below that, half only while the PC
  can't hold two thirds of the refresh rate. A limit that leads to no made frames is lifted and retried later. It never writes the
  player's limit. The game loop and the code that scales chances by the limit ask `AhriFrameCap` instead.
- Simulated on 60 and 75 Hz (25 to 62 FPS): new image in 93 to 100% of refreshes. Real frames are seen 0 to 2.5 ms later on
  average, 3 to 6 ms with vsync on a driver that queues two images (99th percentile about 18 ms). Not yet run in the game.
- Picture, horde captures, 17 to 22 ms ahead, PSNR in dB: day z1 30.4 (guessing 24.7, waiting for the next picture 31.8,
  nothing made 19.6). Storm z1 39.4 against 41.2 for nothing made: thick fog, which does not move with the camera.
- Still visible: a few specks in dense crowds, limbs stay in the last pose, stretched pixels at the leading screen edge.
- Without a `glFlush` after the made image, the AMD driver lost the UI drawn over it.
- Near vehicles, blocks that match nothing in the other image take the motion of what is furthest back. About 3 dB better in
  made up scenes. Not used for characters alone, where it was 0.2 to 0.3 dB worse on the day captures.
- `python tests/ahriframes/run.py` without a capture checks pacing, made up scenes, the path to the screen, and composition compatibility (offscreen FBO skip, size-mismatch skip, screenshot `GL_READ_BUFFER` preservation, custom blend equation reset/restore, split-screen layout transition, and live resize target reallocation + history reset).
- `AhriComposition.openLayer()` reuses a static zero clear array and `drawLayer()` forces `GL_FUNC_ADD` inside `glPushAttrib` so mod blend equations do not corrupt HUD compositing. `AhriInterpolator`'s `AHEAD` shader falls back to `ImageA` before stretching `ImageB`'s screen edge on disoccluded borders.
- Benchmark runs write `frame_generation` with the counts and the gaps between made and real images.

### Parity with the game's drawing

`parity=1` takes paused shots with each part of Ahri swapped for the game's own drawing; `bench/ahri_parity.py` compares them.
With 250 extra zombies: by day at most 1 level of difference. In a storm between 255 and 1286 pixels of 5 million differ by
more than 2, all from the character models: a band of about 6 levels around silhouettes, on what is behind them. Root cause
found and fixed 22 December 2026: `AhriModelLighting.collect` compacted active lights into slots `0..count-1`, shifting
`Light0Direction` used unconditionally by PZOE's `pzoWetChar` sheen. Preserving exact stock light slots `0..4` (and directions
of zero-attenuation lights) fixes it; verified offline in `OpaqueProbe` and `AdapterProbe.checkWetLightSlotParity`. No missing
bodies were found, so the reported vanishing bodies are not reproduced.

Until December 21 the benchmark unpaused itself during its screenshots. Paused shots from older runs were not paused.

## Plan going forward

1. **Expand model validation.** The 157-mod run now verifies live static draws with PZOE and alpha-channel textures. Use controlled scenes to compare individual materials, color and depth against stock. Keep tracking draw coverage, render submission, average FPS, 1% lows and GPU memory.
2. **Broaden Ahri's model materials.** Static and skinned meshes, zombies included, now support character effect lights, texture alpha, slot fades, PZO Enhancements and PZO's zombie frame palettes. Vehicles, previews, mannequins and corpse images go through `AhriModelSubmission` with the game's shaders; still to do for them: an in-game picture comparison and FPS. The model-pass loop that mixes Ahri's own static draws with copied-program draws in one slot is now checked offline against stock in `HeldProbe` (with and without frame palettes).
3. **Take ownership of complete world passes.** Extend the chunk and sprite work from buffer submission to owned queues and shader programs. Bring cached chunks, translucent world draws and weather into Ahri with explicit barriers for framebuffer changes, stock fallback draws and external callbacks. Keep resource lifetimes and ordering visible to the profiler.
4. **Finish composition and compatibility coverage.** Own the world, post-processing and UI composition passes. Verify FSR, screenshots, split-screen, resize, shader reloads and known render mods. Promote each path after parity and representative modpack results.
5. **Resume frame generation after the renderer passes are in place.** Use world-only frame history for interpolation and compose the live HUD over generated frames. Verify present order, display pacing, latency and visual artifacts on the actual display. Keep the existing presentation probe available for diagnosing timing.

In-game timing runs require separate approval.
