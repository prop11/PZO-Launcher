"""Offline check: body sprites are prepared in the world, inside the stock profiler frame, with the Intel flush.

python tests/bodyatlas/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    engine, game = str(args.engine.resolve()), str(args.game / "projectzomboid.jar")
    with TemporaryDirectory(prefix="bodyatlas-") as tmp:
        stubs, classes = Path(tmp) / "stubs", Path(tmp) / "classes"
        run([javac, "-nowarn", "-d", str(stubs), *map(str, sorted((here / "stubs").rglob("*.java")))], check=True)
        src = here / "src" / "com" / "pzoptimizer"
        bad = 0
        for name, world in (("PrewarmCheck", str(stubs)), ("PrewarmPatchCheck", game), ("FlushCheck", game)):
            cp = os.pathsep.join([world, engine])
            run([javac, "-nowarn", "-cp", cp, "-d", str(classes), str(src / f"{name}.java")], check=True)
            bad |= run([java, "-Xverify:all", f"-Duser.home={tmp}", "-cp", os.pathsep.join([str(classes), cp]), f"com.pzoptimizer.{name}"], cwd=tmp).returncode
    return bad


if __name__ == "__main__":
    sys.exit(main())
