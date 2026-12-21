<div align="center">

# Multi-Threading for Project Zomboid is Here!

### Project Zomboid Optimizer (PZO)
**Parallel entity culling | AVX2 SIMD math | Zero-stutter chunk streaming**

</div>

---

A lightweight JVM runtime agent (`-javaagent`) and native AVX2 SIMD acceleration engine for **Project Zomboid (Build 42 & Build 41)** across **Windows, Linux / Steam Deck, macOS, and Dedicated Servers**.

Instead of replacing game classes on disk or relying on decompiled class overrides, PZO hooks the JVM at startup and patches game bytecode in memory to fix engine bottlenecks in rendering, chunk loading and horde updates. `projectzomboid.jar` and the game's own class files are never modified; the installer adds `PZOptimEngine.jar` and the native library to the game folder and updates the launcher JSON (`ProjectZomboid64.json`) so the game loads them.

| | |
|---|---|
| **Steam Workshop** | [Project Zomboid Optimiser (Item 3787481250)](https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250) |
| **Wiki & Guides** | [Official PZO Wiki](https://github.com/prop11/PZO-Launcher/wiki) • [Manual Linux](https://github.com/prop11/PZO-Launcher/wiki/Manual-Linux-Installation) • [Zomdroid (Android)](https://github.com/prop11/PZO-Launcher/wiki/Zomdroid-Support-and-Installation) |
| **Releases** | [github.com/prop11/PZO-Launcher/releases](https://github.com/prop11/PZO-Launcher/releases) (`PZO-Setup.zip`, `pzo_optimizer.sh`, `pzo_optimizer.command`, `PZOptimEngine.jar`) |
| **Supported Versions** | **Build 42 (all revisions) & Build 41.78+** on Windows 10/11, Linux (Proton & Native), Steam Deck, macOS, and Android (Zomdroid) |
| **Multiplayer** | In-memory bytecode instrumentation; the game's own class files and `projectzomboid.jar` are never modified. Dedicated server engine included. |

---

## Benchmarks

![PZO and PZO + PZOE vs stock Project Zomboid frame rates](docs/workshop/benchmark_5_5.png)

| Average FPS (vs stock) | Stock | PZO | PZO + PZOE, all enhancements on |
|---|---|---|---|
| Storm at night, zoom 200% | 110 | 497 (+353%) | 287 (+162%) |
| Clear day, zoom 200% | 205 | 575 (+180%) | 380 (+85%) |
| Storm at night, zoom 100% | 298 | 887 (+197%) | 350 (+17%) |
| Clear day, zoom 100% | 410 | 852 (+108%) | 474 (+16%) |

| 1% low FPS (vs stock) | Stock | PZO | PZO + PZOE, all enhancements on |
|---|---|---|---|
| Storm at night, zoom 200% | 41 | 110 (+169%) | 96 (+135%) |
| Clear day, zoom 200% | 52 | 108 (+106%) | 92 (+74%) |
| Storm at night, zoom 100% | 88 | 146 (+65%) | 126 (+43%) |
| Clear day, zoom 100% | 47 | 68 (+43%) | 60 (+27%) |

Measured with PZO's in-engine benchmark harness: a 40-tile walk through a zombie horde on the same save, one run each in December 2026. PZO is 5.5, PZO + PZOE was measured on 5.0.3, stock is Build 42.23 RC2. Frame generation was off. Ryzen 7 7800X3D, Radeon RX 7900 XTX, 3440x1440.

### Older run: PZO 1.5.8.1 on Build 42.22

![PZO 1.5.8.1 vs stock Project Zomboid frame rates](docs/benchmark_b42_22_pzo_158.svg)

| Scenario | Zoom | Stock avg FPS | PZO avg FPS | Gain | 1% low FPS (stock -> PZO) |
|---|---|---|---|---|---|
| Horde walk (40-tile loop, zombies attacking, clear) | 100% | 214 | 520 | +143% | 36 -> 68 (+91%) |
| Horde walk (40-tile loop, zombies attacking, clear) | 200% | 204 | 441 | +116% | 60 -> 107 (+80%) |
| Horde walk, storm (same loop in heavy rain, fog and lightning) | 100% | 215 | 502 | +133% | 65 -> 123 (+89%) |
| Horde walk, storm (same loop in heavy rain, fog and lightning) | 200% | 111 | 262 | +136% | 43 -> 78 (+81%) |
| Large-area route (200-tile loop at 16 tiles/s, clear) | 100% | 304 | 598 | +97% | 44 -> 80 (+82%) |
| Large-area route (200-tile loop at 16 tiles/s, clear) | 200% | 242 | 450 | +86% | 59 -> 93 (+57%) |
| Large-area route, storm (same route in heavy rain, fog and lightning) | 100% | 239 | 481 | +101% | 62 -> 124 (+99%) |
| Large-area route, storm (same route in heavy rain, fog and lightning) | 200% | 105 | 238 | +127% | 39 -> 68 (+77%) |
| Fast travel (1000 tiles at 33 tiles/s, dusk, clear) | 100% | 182 | 263 | +44% | 22 -> 35 (+61%) |
| Fast travel (1000 tiles at 33 tiles/s, dusk, clear) | 200% | 122 | 180 | +48% | 26 -> 35 (+33%) |
| Fast travel, storm (same run in heavy rain, fog and lightning) | 100% | 162 | 262 | +62% | 35 -> 56 (+59%) |
| Fast travel, storm (same run in heavy rain, fog and lightning) | 200% | 58 | 109 | +87% | 18 -> 31 (+74%) |

Measured with PZO's in-engine benchmark harness: one launch of stock Project Zomboid and one with PZO, each running every scenario in turn on the same save next to the Louisville mall horde (zombies attacking throughout), first in clear weather and then in a forced storm (heavy rain, fog, wind and lightning), at zoom 100% and 200%. Ryzen 7 7800X3D, Radeon RX 7900 XTX, 3440x1440, Build 42.22, FSR off. Runs from 30 Oct 2026 on PZO 1.5.8.1 with the current Unstable changes; results will vary with hardware, mods and settings.

---

## Multi-Core Architecture

Stock Project Zomboid does nearly all of its per-frame work on one game thread. PZO moves the parts that can safely leave it onto worker threads. Zombie AI, physics and the world update stay on the game thread, because the game's state and its Lua VM are not thread-safe.

### 1. Zombie Bone Math (`BoneBatch`)
* **Split update**: each zombie's blend weights, body angles and movement are done in place; the bone, twist, model and skin transforms are queued.
* **Run across cores**: the queue runs on the frame workers (the game thread helps) before rendering, so the frame still draws the current pose.
* **Self-checking**: sampled results are recomputed on the game thread, and the feature switches itself off for the session if they ever differ.

### 2. Zombie Action Variables (`ActionParallel`)
* **Pre-read on workers**: most of a zombie's action update is reading animation variables. The safe ones are read on the frame workers, then each zombie finishes its update on the game thread in the original order.
* **Single player only**; zombies that read each other mid-update are left on the stock path.

### 3. Puddles (`PuddleFrameCache`)
* **Built across cores**: with many puddles on screen, the frame workers choose and prepare them each frame. The result is the same as the game's own.

### 4. Chunk Streamer Wake-Up (`StreamerWake`)
* **No waiting**: stock Project Zomboid's background chunk loader can sleep up to 140 ms before it notices a request. PZO wakes it straight away.

---

## Ahri Renderer (new in 5.0)

Ahri is PZO's own engine for drawing the world and characters, and for the busiest work on the game thread. It is on for everyone and has one switch: the **Ahri Renderer** card on the Graphics page of the Optimiser settings (F10). The change takes effect on the next launch.

* **Draws the world and characters itself**: work that hasn't changed since the last frame is reused instead of being rebuilt, and characters are drawn in batches.
* **Spreads the work**: zombie and drawing preparation runs on the frame workers alongside the game thread.
* **Faster loading**: shaders, animation sets and texture pages are prepared ahead and cached on disk, so later launches reach the world sooner.
* **Frame generation (experimental, off by default)**: shows extra pictures between real frames without holding real frames or input back. Turn it on in the same card. PZO picks the FPS limit it needs for your monitor by itself, 60 and 75 Hz included.
* **Safe fallback**: if the graphics driver crashes while Ahri is drawing, PZO hands drawing back to the game and says so on the card.

If the picture looks wrong or the game becomes unstable, switch the card off and report it on [GitHub issues](https://github.com/prop11/PZO-Launcher/issues).

---

## Render Optimizations

### High-Precision Timer & GC Tuning (`HighPrecisionTimer`)
* **Windows Multimedia Timer**: Sets the OS timer resolution to 1.0ms for consistent frame pacing and reduced micro-stutter.
* **Low-Latency GC Tuning**: Optimizes G1GC heap regions and background collection thresholds to prevent stop-the-world pauses during driving and combat.

---

## Installation

### Windows
1. Download **`PZO-Setup.zip`** from [GitHub Releases](https://github.com/prop11/PZO-Launcher/releases).
2. Right-click the trusted ZIP and choose **Properties**. If you see **Unblock**, check it and click **OK**. Do this **before** extracting: with Smart App Control on, Windows otherwise blocks **install.bat** without saying why.
3. Right-click the ZIP and choose **Extract All**. Open the extracted folder and double-click **install.bat** (it may appear as **install**).
4. Select your game, keep the suggested settings, and choose **Review changes**, then **Install PZO**. The wizard tells you how to start the game when it finishes.

Use **Advanced options** to choose an earlier release, change how you start the game, or adjust its memory settings.

Install and Update download the selected engine JAR from GitHub. Setup writes `preserve_gc: true` in `Zomboid/Lua/pzo_config.json` so compatible engines keep the configured collector on startup.

Run Setup again to update, repair the launcher configuration, or uninstall. If Java reports multiple garbage collectors, choose **Repair** to rebuild the launch settings using your installed engine.

### Linux & Steam Deck (SteamOS)

Use Python 3.9 or newer. Setup opens the desktop wizard when Tk is available. Add `--cli` to use the terminal.

1. Download **`PZO_Optimizer_macOS_Linux.zip`** from [GitHub Releases](https://github.com/prop11/PZO-Launcher/releases).
2. Open a terminal in the extracted folder and run:
   ```bash
   chmod +x pzo_optimizer.sh && ./pzo_optimizer.sh
   ```
3. Launch Project Zomboid normally through Steam.
*(Prefer manual setup? See the [Manual Linux Installation Guide](https://github.com/prop11/PZO-Launcher/wiki/Manual-Linux-Installation)).*

### macOS (Apple Silicon & Intel)

Use Python 3.9 or newer. Setup opens the desktop wizard when Tk is available and uses the terminal otherwise.

1. Download **`PZO_Optimizer_macOS_Linux.zip`** from [GitHub Releases](https://github.com/prop11/PZO-Launcher/releases).
2. Double-click **`pzo_optimizer.command`** (or run `bash pzo_optimizer.sh` in Terminal).
3. Launch Project Zomboid normally through Steam.

### Android (Zomdroid)
Play Project Zomboid on mobile with native box64 translation:
* Follow the [Zomdroid Support & Installation Guide](https://github.com/prop11/PZO-Launcher/wiki/Zomdroid-Support-and-Installation) for instance preparation, Turnip driver selection, thermal throttling mitigations, and mobile RAM sizing (`-Xmx`).

---

## Dedicated Server Optimization (`PZOServerEngine.jar`)

Engineered for dedicated server nodes and 3rd-party game hosts (Indifferent Broccoli, G-Portal, Nitrado, GTXGaming, BisectHosting, Pterodactyl panels, Hetzner, OVH, Docker).

* **Low-Latency Networking**: Pools off-heap direct NIO buffers and expands UDP socket throughput to reduce desync during combat and driving.
* **Multi-Core Zombie Pathfinding**: Scales server-side AI migration across host CPU cores.
* **Asynchronous World Saves**: 256KB disk write buffering for SQLite `.db` tables (`players.db`, `vehicles.db`) and chunk saves, eliminating save-interval lag spikes.

### Dedicated Server Setup:
1. Upload **`PZOServerEngine.jar`** to your server's root directory via SFTP/FTP.
2. In `ProjectZomboid64.json`, keep `"mainClass": "zombie/network/GameServer"` and add `"-javaagent:PZOServerEngine.jar"` to `"vmArgs"`:
   ```json
   "vmArgs": [
       "-javaagent:PZOServerEngine.jar",
       "-Djava.awt.headless=true",
       "-Xmx8G",
       ...
   ]
   ```
3. Restart your server from your host control panel. See [`README_SERVER.md`](README_SERVER.md) for full details.

---

## In-Game Controls & Telemetry

When using the [PZO Steam Workshop Mod](https://steamcommunity.com/sharedfiles/filedetails/?id=3787481250), press **F10** in-game for the **PZO settings** or **F9** for the **profiler**:

* **Settings (F10)**: presets, your most used settings and quick actions on Home, then one page each for graphics, loading and memory, zombies, driving, cleanup and mods. Select a setting to see what it does, what it costs and whether it is recommended for your PC.
* **Profiler (F9)**: frame times, what each mod's scripts cost, slow moments, errors and mod problems.

---

## Compatibility

* **Mod Compatibility**: 100% compatible with all standard Lua mods, vehicle packs, weapon overhauls, tilepacks, and custom maps.
* **ZombieBuddy Coexistence**: Fully compatible with **ZombieBuddy** (`zbNative`). PZO automatically detects and preserves `"-agentlib:zbNative"` in `ProjectZomboid64.json`.
* **For mod authors - PZOApi**: if your mod counts frames, drives zombies from Lua or keeps special corpses or items, a few lines with `PZOApi` tell PZO to leave it alone, without making PZO a requirement. See the [PZOApi reference](docs/MODDING_API.md).
* **Zomdroid (Android Mobile)**: Fully supported on ARM64 Android devices via [Zomdroid](https://github.com/udarmolota/zomdroid). The dedicated `zomdroid` branch resolves mobile OpenGL ES / GL4ES shader limits (including red models and vehicle texture units). See the [Zomdroid Support & Installation Guide](https://github.com/prop11/PZO-Launcher/wiki/Zomdroid-Support-and-Installation).

---

## Building from Source

### Requirements
* JDK 17+ (e.g. OpenJDK 17, 21, or 25)
* Python 3.8+ (for release packaging)

### Build Command
```bash
# Compile client and server classes
javac -d bin -cp bin -sourcepath "" $(find src -name "*.java")

# Package distribution JARs and release zip bundles
python3 package_release.py
```

---

## License
Source-available, all rights reserved. Versions up to and including V1.0.2.1 were released under GPL-3.0; every later version is covered by the [PZO Source-Available License](LICENSE), which prohibits redistribution, derivative works and any use of this project by AI systems.
