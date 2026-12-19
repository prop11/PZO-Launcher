"""
Stock vs PZO performance A/B with Java Flight Recorder profiles.

Uses the same in-engine BenchmarkHarness route as fsr_compare.py, run twice on byte-identical copies of a save:

  stock  vanilla JVM flags, no -agentlib; PZOEntrypoint only drives the harness (stock=1 in the bench config),
         so no bytecode patch or governor is active
  pzo    the launcher JSON exactly as installed
  pzo_drawplan_on / pzo_drawplan_off  toggle DrawPlan with CharDrawPrep off
  pzo_chardraw_on / pzo_chardraw_off  toggle CharDrawPrep with DrawPlan and zombie instancing off
  pzo_boneindex_on / pzo_boneindex_off  toggle the bone index lookup memo
  pzo_shadervector_on / pzo_shadervector_off  toggle the shader vector lookup memo
  pzo_ecslookup_on / pzo_ecslookup_off  toggle the ECS component lookup memo
  pzo_lightmemo_on / pzo_lightmemo_off  toggle the chunk lighting vision memo
  pzo_sightmemo_on / pzo_sightmemo_off  toggle the square visibility memo
  pzo_nocap  as pzo, with the unseen-zombie simulation cap disabled (simcap=0)
  pzo_nopuddleworkers  as pzo, with puddles built on the game thread only (puddleworkers=0)
  pzo_noanimmemo  as pzo, with animation nodes picked the stock way (animmemo=0)
  pzo_nobones  as pzo, with the zombie bone batch off (bones=0): bones computed inline on the game thread
  pzo_nopalette  as pzo, with the bulk matrix palette copy off (palette=0)
  pzo_nonew  as pzo, with the 2026-12-05/06 render fixes off: palette copy, bone map cache, lamp light check, translucent sort
  pzo_notsort  as pzo, with the translucent square sort/dedupe off (tsort=0)
  pzo_nomvcheck  as pzo, with the camera matrix bit compare off (mvcheck=0)
  pzo_noskins  as pzo, with the worker skin transform precompute off (skins=0)
  pzo_nofoliage  as pzo, with distant foliage baking off (foliage=0)
  pzo_noscriptcache  as pzo, with the script item lookup memo off (scriptcache=0)
  pzo_notsprites  as pzo, with distant translucent sprite baking off (tsprites=0)
  pzo_nonewfixes  as pzo, with the flies fix and chunk mip cap off (newfixes=0)
  pzo_treebake  as pzo, with distant trees baked into chunk textures (treebake=1)
  pzo_luajit / pzo_noluajit  as pzo, with the Lua compiler forced on / off (luajit=1 / luajit=0)
  pzo_luajit_noic  compiler on, its table read inline caches off (luaic=0)
  pzo_noluajit_nocache  compiler off and the Lua method lookup cache off too (methodcache=0)
  pzo_firstbake  as pzo, with distant first bakes spread over frames (firstbake=1)
  pzo_no18  as pzo, with the options new in 1.8 off (new18=0)
  pzo_g1  as pzo, with G1 (1.9 pause target) instead of ZGC
  pzo_nocompact  as pzo, without -XX:+UseCompactObjectHeaders
  pzo_182cfg  the JVM options 1.8.2 wrote: G1 with a 16 ms target, no compact headers, no MetaspaceSize
              (put the 1.8.2 jar and DLL in the game folder for this one)

Both runs add -XX:StartFlightRecording; BenchmarkHarness dumps it to <run>/profile.jfr before quitting.
ProjectZomboid64.json is backed up and restored around each run, like latestSave.ini and options.ini.

Usage:  python bench/perf_compare.py [--source Mode/SaveName] [--refresh-template] [--zooms 1.0,2.0]
                                     [--route-tiles 40] [--route-speed 8] [--runs stock,pzo] [--repeat 1] [--threat]
                                     [--weather storm] [--time 19] [--route line --route-dir W --route-tiles 1000 --route-speed 33]
                                     [--cores 4]
"""

import argparse
import datetime
import json
import os
import shutil
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import fsr_compare as fc  # noqa: E402

# Vanilla 42.21 launcher flags; -Xmx matches the PZO install so heap size is not what is being compared
STOCK_VM_ARGS = [
    "--enable-native-access=ALL-UNNAMED",
    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
    "-Xmx8192m",
    "-Dzomboid.steam=1",
    "-Dzomboid.znetlog=1",
    "-Djava.library.path=win64/;.",
    "-XX:-CreateCoredumpOnCrash",
    "-XX:-OmitStackTraceInFastThrow",
    "-XX:+UseZGC",
    # PZOEntrypoint loads the agent itself, as the PZO launch does (-javaagent / -agentlib:instrument can't load
    # through the game exe). Stock mode then registers only the harness's render thread timer; no game patch is applied
    "-XX:+EnableDynamicAgentLoading",
]


def jfr_arg(run_dir):
    return "-XX:StartFlightRecording=settings=profile,filename=%s" % os.path.join(run_dir, "exit.jfr")


LOOKUP_PRESETS = {
    "pzo_boneindex": "boneIndexLookup",
    "pzo_shadervector": "shaderVectorLookup",
    "pzo_ecslookup": "ecsComponentLookup",
    "pzo_lightmemo": "lightMemo",
    "pzo_sightmemo": "sightMemo",
}


def write_launcher_json(path, original, run, run_dir, heap=None):
    data = json.loads(json.dumps(original))
    if run == "stock":
        data["vmArgs"] = list(STOCK_VM_ARGS)
    data["vmArgs"] = [a for a in data["vmArgs"] if not a.startswith("-XX:StartFlightRecording") and not a.startswith("-Dpzo.mod_paced") and not a.startswith("-Dpzo.zombie_lod")]
    if run in ("pzo_drawplan_off", "pzo_drawplan_on"):
        flags = ("-Dpzo.drawPlan", "-Dpzo.charDrawPrep")
        data["vmArgs"] = [arg for arg in data["vmArgs"] if not arg.startswith(flags)]
        data["vmArgs"] += [
            "-Dpzo.drawPlan=" + ("true" if run == "pzo_drawplan_on" else "false"),
            "-Dpzo.charDrawPrep=false",
        ]
    if run in ("pzo_chardraw_off", "pzo_chardraw_on"):
        flags = ("-Dpzo.charDrawPrep", "-Dpzo.drawPlan", "-Dpzo.zombieModelBatch")
        data["vmArgs"] = [arg for arg in data["vmArgs"] if not arg.startswith(flags)]
        data["vmArgs"] += [
            "-Dpzo.charDrawPrep=" + ("true" if run == "pzo_chardraw_on" else "false"),
            "-Dpzo.drawPlan=false",
            "-Dpzo.zombieModelBatch=false",
        ]
    lookup_run, _, lookup_mode = run.rpartition("_")
    if lookup_run in LOOKUP_PRESETS and lookup_mode in ("off", "on"):
        prefixes = tuple("-Dpzo." + key + "=" for key in LOOKUP_PRESETS.values())
        data["vmArgs"] = [arg for arg in data["vmArgs"] if not arg.startswith(prefixes)]
        data["vmArgs"] += [
            "-Dpzo." + key + "=" + str(preset == lookup_run and lookup_mode == "on").lower()
            for preset, key in LOOKUP_PRESETS.items()
        ]
    if run in ("without", "pzo_without", "pzo_nopacer_nolod"):
        data["vmArgs"].append("-Dpzo.mod_paced=0")
        data["vmArgs"].append("-Dpzo.zombie_lod=0")
    elif run in ("with", "pzo_with"):
        data["vmArgs"].append("-Dpzo.mod_paced=1")
        data["vmArgs"].append("-Dpzo.zombie_lod=1")
    elif run == "pzo_nopacer":
        data["vmArgs"].append("-Dpzo.mod_paced=0")
        data["vmArgs"].append("-Dpzo.zombie_lod=1")
    elif run == "pzo_nolod":
        data["vmArgs"].append("-Dpzo.mod_paced=1")
        data["vmArgs"].append("-Dpzo.zombie_lod=0")
    gc_flags = ("-XX:+UseZGC", "-XX:+UseG1GC", "-XX:MaxGCPauseMillis", "-XX:InitiatingHeapOccupancyPercent")
    if run == "pzo_g1":
        data["vmArgs"] = [a for a in data["vmArgs"] if not a.startswith(gc_flags)]
        data["vmArgs"] += ["-XX:+UseG1GC", "-XX:MaxGCPauseMillis=20", "-XX:InitiatingHeapOccupancyPercent=45"]
    elif run == "pzo_nocompact":
        data["vmArgs"] = [a for a in data["vmArgs"] if "UseCompactObjectHeaders" not in a]
    elif run == "pzo_182cfg":
        data["vmArgs"] = [a for a in data["vmArgs"] if not a.startswith(gc_flags) and "UseCompactObjectHeaders" not in a
                          and not a.startswith("-XX:MetaspaceSize")]
        data["vmArgs"] += ["-XX:+UseG1GC", "-XX:MaxGCPauseMillis=16"]
    if heap and run != "stock":
        data["vmArgs"] = [a for a in data["vmArgs"] if not a.startswith(("-Xms", "-Xmx"))]
        data["vmArgs"] += ["-Xms%dm" % heap[0], "-Xmx%dm" % heap[1]]
    # The version blocks get added to the main list by the game's launcher; keep them from adding a collector
    for block in data.get("windows", {}).values():
        if isinstance(block, dict) and "vmArgs" in block:
            block["vmArgs"] = [a for a in block["vmArgs"] if not a.startswith(gc_flags) and "UseCompactObjectHeaders" not in a]
    data["vmArgs"].append(jfr_arg(run_dir))
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--game-dir", default=r"K:\SteamLibrary\steamapps\common\ProjectZomboid")
    ap.add_argument("--out", default=os.path.join(fc.ZOMBOID, "pzo_bench", "perf_" + datetime.datetime.now().strftime("%Y%m%d_%H%M%S")))
    ap.add_argument("--source", help="Mode/SaveName for the bench template (default: current latest save)")
    ap.add_argument("--refresh-template", action="store_true")
    ap.add_argument("--template", default=fc.TEMPLATE_NAME,
                    help="bench save to run (in the --source mode folder, Apocalypse by default), e.g. pzo-bench-alife")
    ap.add_argument("--alife-scene", action="store_true",
                    help="spawn Project A-Life's perf lab scene (100 zombies, 8 NPCs, fixed seed) when warm-up starts")
    ap.add_argument("--luasample", action="store_true",
                    help="sample the game's Lua call stack during routes; writes lua_profile.txt into each run folder")
    ap.add_argument("--zooms", default="1.0,2.0")
    ap.add_argument("--route-tiles", type=int, default=40)
    ap.add_argument("--route-speed", type=float, default=8.0)
    ap.add_argument("--timeout", type=int, default=600)
    ap.add_argument("--runs", default="stock,pzo",
                    help="comma-separated configurations")
    ap.add_argument("--repeat", type=int, default=1)
    ap.add_argument("--threat", action="store_true",
                    help="zombies see and attack the player (death still prevented) so AI/combat cost is measured")
    ap.add_argument("--weather", choices=["clear", "storm"], default="clear",
                    help="storm: forced heavy rain, full fog, wind and periodic lightning")
    ap.add_argument("--time", type=float, default=12.0, help="time of day (hours)")
    ap.add_argument("--route", choices=["square", "line"], default="square",
                    help="line: one straight leg of --route-tiles at --route-speed (fast travel)")
    ap.add_argument("--route-dir", choices=["E", "W", "N", "S"], default="W")
    ap.add_argument("--cores", type=int, default=0,
                    help="pin the game to this many physical cores (with SMT siblings) to stand in for a smaller CPU")
    ap.add_argument("--start", help="x,y[,z] tile to test at instead of the save's position")
    ap.add_argument("--plan", help="segments run in one launch: name,route,tiles,speed,dir,time,weather,threat[,off];... (off: stockmodels+streamedpalette)")
    ap.add_argument("--heap", help="start,max heap in MB for the PZO runs, e.g. 4096,8192 (what a 16 GB PC gets)")
    ap.add_argument("--no-focus", action="store_true",
                    help="do not bring the game window to the front when it opens")
    args = ap.parse_args()

    if fc.game_running():
        sys.exit("Project Zomboid is already running - close it first.")
    existing = os.path.isdir(os.path.join(fc.SAVES, "Apocalypse", args.template))
    if args.source:
        mode, name = args.source.replace("\\", "/").split("/", 1)
        source = (mode, name)
    elif args.template != fc.TEMPLATE_NAME and existing and not args.refresh_template:
        # A named bench save that already exists needs no source save
        source = ("Apocalypse", args.template)
    else:
        source = fc.read_latest_save()
        if source[1] in (fc.WORK_NAME, fc.TEMPLATE_NAME):
            sys.exit("latestSave.ini points at the bench save (an interrupted run?); pass --source Mode/SaveName")
    if args.refresh_template and source[1] == args.template:
        sys.exit("--refresh-template needs --source pointing at another save")
    mode, template = fc.ensure_template(source, args.refresh_template, args.template)
    os.makedirs(args.out, exist_ok=True)

    launcher_json = os.path.join(args.game_dir, "ProjectZomboid64.json")
    with open(launcher_json, encoding="utf-8") as f:
        original_text = f.read()
    original = json.loads(original_text)
    shutil.copy2(launcher_json, os.path.join(args.out, "ProjectZomboid64.json.original"))

    summary = []
    try:
        for rep in range(args.repeat):
            for run in [r.strip() for r in args.runs.split(",") if r.strip()]:
                label = run if args.repeat == 1 else "%s_%d" % (run, rep + 1)
                run_dir = os.path.join(args.out, label)
                os.makedirs(run_dir, exist_ok=True)
                print("[%s]" % label)
                write_launcher_json(launcher_json, original, run, run_dir, [int(x) for x in args.heap.split(",")] if args.heap else None)
                extra = {"stock": 1} if run == "stock" else {}
                if run == "pzo_nocap":
                    extra["simcap"] = 0
                if run == "pzo_nopuddleworkers":
                    extra["puddleworkers"] = 0
                if run == "pzo_noanimmemo":
                    extra["animmemo"] = 0
                if run == "pzo_nobones":
                    extra["bones"] = 0
                if run == "pzo_nopalette":
                    extra["palette"] = 0
                if run == "pzo_nonew":
                    extra["palette"] = 0
                    extra["bonemap"] = 0
                    extra["lamplight"] = 0
                    extra["tsort"] = 0
                if run == "pzo_notsort":
                    extra["tsort"] = 0
                if run == "pzo_nomvcheck":
                    extra["mvcheck"] = 0
                if run == "pzo_noskins":
                    extra["skins"] = 0
                if run == "pzo_nofoliage":
                    extra["foliage"] = 0
                if run == "pzo_noscriptcache":
                    extra["scriptcache"] = 0
                if run == "pzo_notsprites":
                    extra["tsprites"] = 0
                if run == "pzo_treebake":
                    extra["treebake"] = 1
                if run == "pzo_luajit":
                    extra["luajit"] = 1
                if run == "pzo_noluajit":
                    extra["luajit"] = 0
                if run == "pzo_luajit_noic":
                    extra["luajit"] = 1
                    extra["luaic"] = 0
                if run == "pzo_noluajit_nocache":
                    extra["luajit"] = 0
                    extra["methodcache"] = 0
                if run == "pzo_firstbake":
                    extra["firstbake"] = 1
                if run == "pzo_no18":
                    extra["new18"] = 0
                if args.start:
                    extra["start"] = args.start
                if run == "pzo_nonewfixes":
                    extra["newfixes"] = 0
                if run in ("without", "pzo_without", "pzo_nopacer_nolod"):
                    extra["mod_paced"] = 0
                    extra["zombie_lod"] = 0
                elif run in ("with", "pzo_with"):
                    extra["mod_paced"] = 1
                    extra["zombie_lod"] = 1
                elif run == "pzo_nopacer":
                    extra["mod_paced"] = 0
                    extra["zombie_lod"] = 1
                elif run == "pzo_nolod":
                    extra["mod_paced"] = 1
                    extra["zombie_lod"] = 0
                if args.threat:
                    extra["threat"] = 1
                extra.update({"weather": args.weather, "time": args.time, "route": args.route, "route_dir": args.route_dir})
                if args.plan:
                    extra["plan"] = args.plan
                if args.luasample:
                    extra["luasample"] = 1
                if args.alife_scene:
                    extra["alife_scene"] = 1
                data = fc.run_game(args, mode, template, label, run_dir, [], extra)
                if data is None:
                    print("  no results.json (see %s)" % run_dir)
                    summary.append((label, None))
                    continue
                if not data.get("ok"):
                    print("  run failed:", "; ".join(data.get("notes", [])))
                for z in data.get("zooms", []):
                    seg = ("%s " % z["segment"]) if "segment" in z else ""
                    print("  %szoom %.2f: %.1f fps (1%% low %.1f, p99 %.2f ms)" % (seg, z["zoom"], z["avg_fps"], z["low1_fps"], z["p99_ms"]))
                summary.append((label, data))
    finally:
        with open(launcher_json, "w", encoding="utf-8") as f:
            f.write(original_text)

    with open(os.path.join(args.out, "summary.json"), "w", encoding="utf-8") as f:
        json.dump([{"label": l, "result": d} for l, d in summary], f, indent=2)
    print("results:", args.out)


if __name__ == "__main__":
    main()
