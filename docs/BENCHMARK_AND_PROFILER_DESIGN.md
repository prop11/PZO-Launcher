# PZO benchmarking and profiler reports

Status: first implementation draft.

PZO should offer **Run benchmark** from the main menu and **Save interactive report** from the profiler. A benchmark repeats a controlled workload and measures the difference between configurations. A profiler recording explains where time went during a particular session. Both should open in the same offline report viewer and use the same data model for measurements they share.

## What exists in this checkout

| Component | Existing behavior | Starting point |
| --- | --- | --- |
| `BenchmarkHarness` and `BenchConfig` | Launch-configured benchmark with warmup, settle, timed route, scene settings, screenshots and `results.json`. `stock=1` runs the harness with PZO optimizations disabled and retains benchmark timing instrumentation. | Keep the scene runner and baseline path. Add a user-facing coordinator and preserve the chronological frame series. Keep `BenchConfig` free of game classes because premain reads it before the transformer is registered. |
| Standalone `PZBenchmark` | Windows paired runs with staged profiles and saves, waypoint checks, PresentMon capture and Markdown/JSON comparisons. Its current comparison is PZO versus Chad Optimizer. | Reuse the isolation, quality checks and comparison methods. Add an offline importer for existing run data. |
| `LiveProfiler`, `ProfilerExport`, `ProfilerHtml` | The engine writes `.txt`, `.json`, `.html` and, when available, `.folded` under `Zomboid/PZO`. The HTML embeds its data and already has sortable tables, live frame-time and heap charts and a clickable Lua flame graph. The Build 42 Lua save action shows the text path and mentions JSON. | Surface the existing HTML in the game UI and build on that viewer. A local generated HTML file and its corresponding JSON were present during drafting. |
| `ProfilerSampler` and `BlackBox` | The sampler exports aggregate Lua stacks and already supports in-game function line drill-down. The stutter recorder can show per-frame phases, Lua calls and available thread samples for retained captures. | Offer those details in the report when captured. Record their source, time range and retention limits. |

One export bug should be fixed before promoting the HTML. `ProfilerExport` maps row tags using a single live column dictionary. Recording `M` and `H` rows have different field layouts. For example, the recording's percentage of time in the slowest 1% of frames lands in the `total_ms` column. Recording `K` is a frame-cap recommendation, while live `K` describes a stutter capture. Recording `T` and `F` currently become generic `values` arrays. Distinguish the recording and live producers when decoding these rows, and cover their field mappings with a fixture from a real or synthetic recording.

## Benchmark design

### Player workflow

1. From the main menu, choose **Benchmark**, select the built-in scenario and review the configurations and number of runs. Start with a short route that exercises chunk streaming and a fixed starting population. Use the Louisville horde route as a developer or advanced preset once its fixture and route validation are ready.
2. **Quick run** measures the current PZO configuration once. **Compare** defaults to three matched pairs of PZO enabled versus PZO optimizations disabled, alternating which configuration goes first. Run each trial in a fresh process. Add PZO preset and version comparisons once the same workflow can verify the requested engine and effective settings.
3. Show the run, phase and estimated progress. Warm up and settle before timing. Cancel from the runner, or stop on timeout. Retain completed runs and record a reason for every incomplete trial. Resume from the next incomplete pair using a fresh staged copy.
4. Open `benchmark_<id>.html` on completion. Show the scenario, per-pair results, median paired deltas and the spread across pairs. Choose a run or route segment to see the distribution, frame-time trace, outliers, effective settings and validity checks.

### Execution and isolation

- Extend `BenchmarkHarness` to consume a versioned scenario definition and emit structured phase markers, run status and samples. Keep its existing `pzo-bench.txt` launch path for developer runs. A launcher-side coordinator stages inputs, starts and tracks child processes, validates results and builds the comparison. Expose the coordinator through a CLI first so the main-menu action can call the same runner.
- Create a fresh copy of a prepared single-player benchmark save and isolated user-data profile for every trial. Pin the game build, fixture revision, route checkpoints, weather, time, zoom, render resolution, cap/VSync, mod list and JVM options. Where a comparison intentionally varies a setting, record it as part of the configuration. Use temporary launcher or game staging where required and verify that the live save, launcher, PZO config and mod lists are untouched. Confirm that the target build honors the isolated user-data path on every supported launch path.
- Call the built-in baseline **PZO optimizations disabled** and record which benchmark hooks remain. A future comparison against a fully stock launch needs the same workload and capture source on both sides. Verify applied modes from runtime flags or logs, including when an integrity or compatibility check puts PZO into stand-down.
- Start with the harness's existing game-loop frame interval on both sides, labeled as such. Store ordered intervals and elapsed time with segment IDs before making a sorted copy for summaries. On Windows, add optional PresentMon application present intervals using the standalone harness's process, swap chain and timing-window checks. Present call intervals, displayed cadence and game-loop intervals need distinct series and metric names. Compare matching sources and basis only. [PresentMon console capture documentation](https://github.com/GameTechDev/PresentMon/blob/main/README-ConsoleApplication.md)
- Use the same lightweight capture settings for scored trials. Close the profiler overlay and disable deep Lua timings, stack sampling and other extra diagnostics for the scored pass. Offer **Profile this scenario** as a separate run under the same scenario settings and label the profiling overhead. Audit benchmark-triggered timers and JFR events for symmetry before enabling them in scored runs.

### Metrics and validity

- Use one versioned calculation across the benchmark outputs. The standalone harness already implements average FPS as `1000 / mean(frame_ms)`, nearest-rank percentiles and low FPS as `1000 / mean(slowest ceil(N * fraction) frame_ms)`. Align the in-engine calculation to that contract for new reports. Keep algorithm and source metadata on imports so legacy values retain their meaning. For short captures, disclose how many frames contributed to each tail statistic.
- Lead with p50, p95 and p99 frame time, 1% low FPS and frames over 33.3, 50 and 100 ms. Show average FPS, 0.1% low, frame count, duration and worst frame in the detail view. Include hitch counts per minute when comparing intervals of different lengths. Keep raw frame times so users can check the stats or recalculate them.
- Compare the same scenario revision, route segments, capture mode and effective workload. Check route completion, focus, missing frames, scene/settings differences, workload drift such as zombies targeting the player, and time spent at a cap. Make expected workload and tolerance part of the scenario. Explicitly mark failed or incomparable runs and exclude them from the headline result. Show a shared-segment comparison for eligible partial runs in its own view, with the exact overlap and checks visible.
- Show the per-pair values and deltas alongside the median. With three pairs, show the observed spread and sample count. Record PZ/PZO versions, scenario revision, capture method, relevant effective settings and workload observations alongside each result.

## Interactive profiler export

### Format and sharing

| File | Use |
| --- | --- |
| Self-contained `.html` | Default artifact to share. Double-click in a browser. Embed the viewer, data and styles, with local navigation, search, zoom and tooltips. A copied tab or selection fragment reopens that view for anyone who has the same report. Give the HTML a print summary for static sharing. |
| Versioned `.json` | Source data for import, comparison and report regeneration. Include units, capture provenance and retention limits. Keep compatibility for consumers of the current JSON or add the new schema alongside it during migration. |
| `.csv` and `.folded` | Optional frame-series and table export for spreadsheets and scripts, plus the existing Lua stack export for external viewers. Speedscope accepts collapsed stacks and its own sampled JSON format. Use timestamped samples for a future time-aligned stack export when the capture actually retains them. [Speedscope import formats](https://github.com/jlfwong/speedscope/wiki/Importing-from-custom-sources) |
| `.zip` | Optional bundle for long captures or support submissions, with a standalone HTML summary and explicit JSON/CSV attachments. Files inside the bundle stay usable after extraction. |

Offer **Open report**, **Show in folder** and **Copy summary** after a save, and keep the legacy text export and path-returning bridge operation working. Add a structured export result for new callers with the status and path of each artifact. Remote profiler exports should continue to save on the server with the admin check, returning a filename or reference. A local shareable copy can be delivered by the server operator.

Use one snapshot for all formats. Default the shareable HTML to fields needed for analysis, with game/PZO versions and a coarse hardware and settings summary. Omit player/server identifiers, local paths, raw error messages and stacks that could contain identifying strings unless the user explicitly includes that detail or it can be reliably sanitized. Apply the same field rules to embedded data, folded stacks and shareable bundle contents. Show a preview of what is included. Keep full diagnostic exports available as a separate local action.

### Views and drill-down

- **Summary.** Frame-time distribution, frame budget markers, phase breakdown, top mods and biggest recorded spikes. Identify whether data came from a finished recording or a rolling live window, and label the game-loop or presentation basis. Label inclusive phases and overlapping attribution, such as Lua inside chunks, so viewers can interpret totals correctly.
- **Timeline.** Brush a time range and see frame times, GC, heap and available workload and stutter markers on aligned axes. Preserve extrema when downsampling. On zoom, load retained detail for the visible time range. Legacy `T` data can show the maximum for each of its 120 buckets. Individual frames require the retained frame series. GC or Lua correlations require events captured on the same time origin.
- **Stutters.** Select a slow frame or retained BlackBox capture to see frame phases, top Lua work and captured call or thread context. In existing exports the slowest recording frames and the BlackBox capture list can be shown immediately. Add the underlying retained BlackBox frame and call data to enable further drill-down. Label sampled or coincident activity as such.
- **Mods and hot code.** Filter and search across mods, events and scripts. Click a mod to see its handlers, sample counts, call count and self/inclusive cost where available. Link to stack or source line information when captured and permitted in the export. The existing folded stacks support a capture-wide flame graph. A flame graph filtered to a selected time range requires timestamped samples.
- **Other evidence.** Keep searchable views for loading, network, memory, errors, overrides and profiler cost. Show capture windows and truncation in each view. Use pagination or virtualization for long tables, keyboard-accessible controls and a data table for key chart series.

### Data and export implementation

- Define a typed, versioned snapshot that distinguishes `profile` from `benchmark`, records build and capture metadata, and gives recordings and benchmark runs stable IDs. Give events and samples a monotonic time relative to their capture start. Carry an explicit origin and window for rolling summaries. Use stable mod, script and capture IDs for links. Represent missing series and truncated data explicitly.
- First adapt `LiveProfiler` and existing tagged rows into the model. Keep the Lua polling protocol in place. Capture the completed recording and current live state on their owning thread and copy only the bounded data needed for export. Do serialization, report generation and file writes on a worker. Avoid adding per-frame allocations or I/O to feed the viewer. Cap the amount of retained raw data and show what was retained.
- Package the current HTML template with the engine. Keep scripts and styles local, render data-derived text through safe DOM APIs and escape embedded JSON at the script boundary. Use unique export IDs, temporary files and atomic publication of each finished artifact. Report partial write failures accurately, and skip launching the browser until the HTML write succeeds.

## Implementation order and release checks

1. **Make the current export usable.** Correct recording/live row mappings and the recording duration label. Surface the HTML path and add the open action. Bring the recorded timeline and slow-frame table into the browser overview. Check snapshots with and without recordings or folded stacks, Unicode mod names, repeated saves, write failures and server-admin export behavior.
2. **Ship a shareable report.** Add the versioned snapshot, searchable mod/script drill-down, shareable field filtering and the retained frame timeline. Build the overview and drill-down with a fixture containing known spikes and GC times. Verify the same report opens directly from disk while offline, key controls work by keyboard, a large capture remains responsive and values in the page match the underlying data. Measure the overhead of capture and save separately.
3. **Productize one benchmark.** Build the CLI coordinator around one isolated scenario and the existing harness. Generate quick-run and paired reports with the same viewer. Check that warmup stays out of the measurements, runs are isolated, A/B order alternates, canceled/crashed runs preserve valid data and unsupported game builds are handled before launch. Import a saved standalone benchmark batch to exercise the viewer before running new sessions. Run an A/A repeatability check and inspect a known workload change before deciding which scenarios and thresholds are suitable for public comparisons.
4. **Add deeper diagnosis and comparisons.** Add captured BlackBox details, time-aligned Lua samples if the overhead is acceptable, Windows presentation timing, more scenarios and PZO preset/version comparisons. Set scenario duration, fixture footprint and retention limits from the first implementation's measurements.
