"""Offline check of the ModLuaPerformance patches and LuaEventPatches' clock-event spreading against the installed mod files (stock vs patched Lua parity under
stubs), the PZOSquareSprite helper on real game objects, and the clock-event queue.

python tests/modluaperf/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from shutil import copy2
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys

WORKSHOP = Path("K:/SteamLibrary/steamapps/workshop/content/108600")
FILES = {
    "authz": [WORKSHOP / "2335368829/mods/Authentic Z - Current/42/media/lua/client/AuthenticZ_GroundItemSpawner.lua",
              WORKSHOP / "2335368829/mods/Authentic Z - Lite/42/media/lua/client/AuthenticZ_GroundItemSpawner.lua"],
    "gaspump": [WORKSHOP / "3755993986/mods/GasPumpIndicator/42/media/lua/client/GasPumpIndicator.lua"],
    "propane": [WORKSHOP / "3763470184/mods/PropaneExchangeCabinet/42/media/lua/server/PropaneCabinetSpawn.lua"],
    "damn": [WORKSHOP / "3171167894/mods/damnlib/42.20/media/lua/server/DAMN_Spawns.lua",
             WORKSHOP / "3171167894/mods/damnlib/42.17/media/lua/server/DAMN_Spawns.lua"],
}


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    game_jar = args.game / "projectzomboid.jar"
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    engine = str(args.engine.resolve())
    pairs = [f"{label}={p}" for label, paths in FILES.items() for p in paths if p.is_file()]
    missing = [str(p) for paths in FILES.values() for p in paths if not p.is_file()]
    for m in missing:
        print("SKIP (not installed) " + m)
    with TemporaryDirectory(prefix="modluaperf-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        cp = os.pathsep.join((str(game_jar), engine))
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java"))),
             *(str(here.parent.parent / "src/com/pzoptimizer" / f) for f in ("ModLuaPerformance.java", "LuaSquareScan.java"))],
            check=True)
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        cp = os.pathsep.join((str(classes), engine, str(game_jar), str(args.game)))
        code = run([java, "-cp", cp, "com.pzoptimizer.ModLuaPerfCheck", str(here / "lua"), *pairs], cwd=work).returncode
        return run([java, "-cp", cp, "com.pzoptimizer.TimedSpreadCheck"], cwd=work).returncode or code


if __name__ == "__main__":
    sys.exit(main())
