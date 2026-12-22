"""Offline check: Ahri Game step 3.3 (TileReplay) and step 3.5 (TileParallel + ModDrawLists splicing).

python tests/tilereplay/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    ap.add_argument("--asm", type=Path, default=Path(__file__).resolve().parents[2] / "third_party" / "asm" / "pzo-asm-shaded.jar")
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    game_cp = [str(args.game / "projectzomboid.jar")] + [
        str(p) for p in sorted(args.game.glob("*.jar"))
        if p.name != "projectzomboid.jar" and not p.name.startswith("PZO")
    ]
    cp = os.pathsep.join([str(args.engine.resolve()), str(args.asm), *game_cp])
    with TemporaryDirectory(prefix="tilereplay-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.TileReplayAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        agent_classes = [p.name for p in sorted((classes / "com" / "pzoptimizer").glob("TileReplayAgent*.class"))]
        jar_args = [jar_tool, "cfm", str(agent), str(manifest)]
        for cname in agent_classes:
            jar_args += ["-C", str(classes), f"com/pzoptimizer/{cname}"]
        run(jar_args, check=True)
        return run([
            java, "-Xverify:all",
            f"-Duser.home={tmp}",
            "-Dpzo.drawPlan=true",
            "-Dpzo.drawPlan.backoff=off",
            "-Dpzo.ahriGame=true",
            "-Dpzo.ahriTileReplay=true",
            "-Dpzo.ahriTileParallel=true",
            f"-javaagent:{agent}",
            "-cp", os.pathsep.join([str(classes), cp]),
            "com.pzoptimizer.TileReplayCheck"
        ], cwd=work).returncode


if __name__ == "__main__":
    sys.exit(main())
