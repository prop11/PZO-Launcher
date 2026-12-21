# Zombie rendering on Build 42.23

All new paths are opt-in. Enable the ordered palette path with `-Dpzo.zombieFramePalette=true`. It selects an SSBO on OpenGL 4.3+ and a texture buffer on OpenGL 3.3+. Use `-Dpzo.zombieLod.forceTextureBuffer=true` to force the second backend on a capable driver. This option takes precedence over the existing deferred `ZombieModelBatch` queue. No changes to the game's asset files are required.

## 1. Frame palettes and ordered instancing

The installed `basicEffect.vert` reads up to 60 bones, and `Shader.startCharacter` uploads the stock `FloatBuffer` with transpose enabled. The buffer uses four consecutive FP32 vec4 values per bone. This preserves all 16 source values and runs the original position, normal, depth and scale expressions. Each render slot shares uploaded palettes for clothing with the same animation player and skinning data. GL pages are orphaned on reuse and kept separate when the backend reaches its page limit. Unsupported draws still use the uniform palette.

| Storage | Per bone | 1,000 zombies at 60 bones, one palette each |
| --- | ---: | ---: |
| Implemented FP32 mat4 | 64 B | 3.66 MiB |
| Possible FP32 affine 3x4 after validation | 48 B | 2.75 MiB |
| Proposed per-draw instance record | 80 B | 78 KiB for 1,000 draw items |
| Proposed stock light payload per draw item | 160 B | 156 KiB for 1,000 draw items |

The proposed 80-byte record has a vec4 tint and alpha, a vec4 for hue, depth bias, target depth and scale, a vec4 for UV scale and overlay weights, a uvec4 for palette and texture indices, and a vec4 for ambient and flags. A full per-instance MVP is another 64 bytes unless the shared camera and stock character transform can reconstruct it. The light payload is five direction and five color vec4s. These records are a budget for extending instancing across character slots. Same-slot runs share shader properties and a palette. Cross-slot runs use the existing instancing record for per-draw state and store one SSBO palette offset per instance.

A frame page is at most 4 MiB. A device with a 65,536-texel texture-buffer limit fits 273 60-bone palettes per 1 MiB page and needs four pages for 1,000. The current implementation caps the arena at eight pages and allocates pages on demand. Multiple skinning targets per character add palettes. A three-frame explicit upload ring for 1,000 palettes would reserve 11 MiB before per-item data. The current orphaning path delegates old in-flight storage lifetime to the driver.

```glsl
// Four vec4 values are raw stock matrix upload data.
mat4 bone(int firstTexel, int joint) {
    int i = firstTexel + 4 * joint;
    return transpose(mat4(row(i), row(i + 1), row(i + 2), row(i + 3)));
}
// row(i) reads an SSBO vec4 or texelFetch(samplerBuffer, i).
// Cross-slot runs resolve firstTexel with
// instancedStructs[gl_InstanceID].PzoPaletteBase.
```

`ModelSlotRenderData.performRenderCharacter` emits body and clothing in list order. The old deferred queue groups by model and draws later. OpenGL orders primitives by instance index inside an instanced draw, which permits the new path to merge adjacent draws with the same mesh, material, palette, cull settings, tint, depth and lighting within one character slot. On OpenGL 4.4+ it also groups adjacent compatible opaque single-layer characters and eligible same-material layers adjacent across a character boundary. Camera-only commands may sit between those draws. Any other operation breaks the run. Collapsing non-adjacent bodies across intervening clothing, cutouts, blended layers or scene draws would change the global sequence. Texture arrays or per-instance material fields can make more adjacent runs compatible. They cannot make a reorder equivalent. [Khronos primitive order](https://wikis.khronos.org/opengl/Primitive_Order)

The stock shader and its existing material binding handle SmartTexture blood, dirt, tears and per-item tint. Custom shader names, unsupported skinning inputs, software mesh work, cards and texture targets use stock draws. The palette source rewrite runs after committed character shader patches. A program with a compatible palette declaration and bone reads keeps PZOE's effects. A palette link failure retries the patched program with the stock matrix uniforms. Watch for slot reuse and stale page offsets, transpose errors, model-target bone remaps, outline and card passes, and blended overlap or equal-depth ties during comparison. Test default textures, cutout layers and changing SmartTextures with stock character shader output under both backends. Test stock depth/alpha edge cases with frame captures.

## 2. Baked animation

Enable baked poses with `-Dpzo.zombieBakedPose=true` together with frame palettes. It uses the game's `ModelTransformSampler` to sample a stable, allowlisted single looping idle or walk track at 30 Hz, then applies the target skeleton's bone offsets and remap. Bake work is paced on the game thread. The bank is an in-memory cache, bounded to 16 MiB of samples on the CPU and 16 MiB of corresponding GPU data. The cache keys include the live clip, source and target skeletons and deferred-root settings. Each skinning target gets its own matrix sequence. Clothing and overlays still use the stock texture/material path.

| Format | Bytes per bone per frame | Eight 2-second clips at 30 Hz, 60 bones |
| --- | ---: | ---: |
| Implemented four FP32 vec4 values | 64 B | 1.76 MiB per set of target palettes |
| Candidate three RGBA16F texels | 24 B | 675 KiB per set of target palettes |
| Proposed instance state for two clips | 32 B | 31.25 KiB for 1,000 zombies |

At a loop seam the next frame wraps to frame zero. The program samples the same animation time used by the stock track. It keeps the stock actor position and facing. The stock sampler accounts for deferred root movement and counter-rotation. Live stock palettes gate entry by validating the character's complete current skinned outfit at four distinct clip phase bands. With a working GPU bank the ordinary far update avoids the full CPU pose solve and skips filling per-draw CPU palettes. Stock gameplay bone readers can request a live solve, and a late renderer fallback can interpolate a CPU palette from the cached frames.

```glsl
mat4 pose = (1.0 - fraction) * bone(frame0, joint)
          + fraction * bone(frame1, joint);
```

The current path keeps stock track advancement, event dispatch, deferred movement and facing. Clip transitions use the stock CPU blend. A future GPU transition could use the two clip IDs, their individual stock phases and the transition weight. A practical distant approximation is to interpolate within each clip, then blend the two skinned positions and normals. A faithful blend of local-space translations and quaternion rotations needs hierarchy evaluation or precomputed transitions. Reject turns with substantial twist, additive layers and masks, per-bone changes, IK, unsupported rig mappings and uncertain attachment consumers. For simple locomotion use the simulation position and the clip's root-removed pose, with phase aligned to the stock track. Allow only playback speed ranges that keep planted-foot error within a pixel at the entry zoom. Escalate to the CPU pose for a turn, slope or stair transition when that test fails.

Crawlers, ragdolls, eating, hits, grapple tracks, unknown clips, model mods and nonstandard shaders should use the CPU path. Keep the CPU pose through unsupported transitions and first validate each clothing target. Cached GPU frames must remain valid until queued render data is retired. Common visible failures include an interpolation across mismatched loop endpoints, an idle-to-walk phase jump, a double-applied root offset, snapped twist and clothing that takes a different fallback frame. No on-disk cache is implemented. If added, include the source clip content, skeleton hierarchy, inverse bind data, sampled root policy, game build and bake revision in the key.

## 3. LOD thresholds

Zoom 1.0 is the game's 100% view. Isometric projection keeps equal-size characters substantially equal in projected height in a view, so zoom is the visual-size control and tile distance protects nearby characters. Start with these thresholds.

| Tier | Entry distance | Entry zoom | Flag |
| --- | ---: | ---: | --- |
| Full CPU rate | Within the entry limits of the other tiers | Any | Default |
| Half-rate visual bone updates | 24 tiles | 1.75 | `-Dpzo.zombieAnimationLod=true` |
| Baked idle and walk poses | 32 tiles | 2.25 | `-Dpzo.zombieBakedPose=true` |
| Atlas impostor | 40 tiles | 2.50 | `-Dpzo.zombieImpostors=true` |

Use `-Dpzo.zombieLod.midTiles=24`, `midZoom=1.75`, `bakedTiles=32`, `bakedZoom=2.25`, `impostorTiles=40` and `impostorZoom=2.5` with the same property prefix to tune them. Exit hysteresis is 3 tiles and 0.15 zoom. In an orthographic camera, testing projected height at the actual display resolution would further protect 4K players from seeing low-detail tiers too clearly.

The CPU-only mid tier supports PZOE shader patches. It limits CPU bone updates to alternate scheduler ticks for stable, single-track local zombies with short update intervals. It holds the latest pose through the skipped tick and keeps the stock animation clock, angles and deferred movement. It returns to a full update on a state or clip change, a rapid turn, a drop in update rate, a nearby player, special poses, or unsupported model use. It keeps the same draw shader and palette format, so it adds no GPU storage and does not by itself reduce palette upload bandwidth. Blending a pair of CPU poses would add another 3.66 MiB for 1,000 60-bone poses and needs a policy for the one-sample delay.

The impostor opt-in uses the existing atlas sprites and the original isometric anchor. The existing generic images lose individual outfits and overlay detail. Keep the 3D model while a sprite is pending, the outfit is modded, or the state, outline or held equipment needs the model. An outfit-faithful atlas with eight directions, sixteen frames, 64x64 RGBA8 pixels and eight outfit variants costs 16 MiB for one clip before mipmaps or depth. Add a ground anchor and depth coverage if implementing outfit-faithful cards. Drawing a pivoted sprite through a gameplay draw hook preserves its queue position and lighting input, but it can still intersect walls or other zombies differently from 3D geometry.

## Validation and expected gain

Ship order by risk is ordered frame palettes, half-rate bone updates, baked animation with visual parity sampling and CPU pose bypass, then impostors. The strict ordered palette path may see few adjacent matches in a layered horde. Baked animation with real CPU bone bypass has the highest potential as a standalone optimization for a CPU-animation-bound wide view. A render-submission-bound horde benefits primarily from the number of draw calls actually eliminated. A fill-limited run can favor impostors if they reduce shaded pixels. There is no measured horde gain yet.

Compare stock draw order with legacy batching disabled against the ordered palette path, then toggle rate reduction, baked animation and impostors one at a time. Use the same save, camera, active mod list, display resolution, time of day and visible zombie count. Add groups at 250, 1,000 and 2,000 visible zombies and include turning, hits, ragdolls, crawlers, wetness, damaged clothing, door occlusion and overlapping translucent silhouettes. Measure warm cache and first bake separately.

- CPU game thread and workers. Time track advancement, animation logic, worker execution and waits, palette build/copy, the bake job and full-rate fallbacks. Report p50 and p95/p99 frame time as well as work counts by tier.
- CPU render thread. Count eligible layers, shared palettes, uploads, bytes, adjacent runs, stock draws and merged draws. Time GL setup and submission independently from present. Enable `-Dpzo.zombieLod.measure=true` for aggregate palette CPU time and asynchronous moving-object GPU timestamps in benchmark results.
- GPU. Compare moving-object pass and full-frame times, draw counts, vertex work and fragment load. The optional queries read old results only after the driver reports availability. Capture one equal camera pose on each backend and inspect draw order, depth writes and blending. [Khronos timer queries](https://wikis.khronos.org/opengl/Timer_Query)
- Platform. Use the GL 3.3 texture-buffer route on a compatible context and compare against GL 4.3+ SSBO runs. Apple's GL 4.1 profile uses the texture-buffer route. [Khronos texture-buffer limit](https://wikis.khronos.org/opengl/GLAPI/glGetBooleanv) [Apple OpenGL 4.1 profile](https://developer.apple.com/documentation/appkit/nsopenglprofileversion4_1core?language=objc)

The patched classes verified against Build 42.23 on its bundled Zulu 25 runtime. An earlier offscreen Windows test linked both scalar palette shaders against the stock fragment shader and checked uniform parity and interpolation by transform feedback on a Radeon RX 7900 XTX. The new cross-slot shader passed offline GLSL validation. No in-world horde comparison or Linux/macOS validation has been completed.

The PZO control menu has Ordered Zombie Model Batching, Half-Rate Bones for Distant Zombies, Baked Poses for Far Zombies, and Flat Pictures for Far Zombies under Zombies > Animation (turn on expert settings). The baked card requires ordered batching. These are restart settings. The JVM threshold overrides remain available.
