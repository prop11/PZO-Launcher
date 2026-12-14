"""Offline check: RelativePathFast gives the stock answer for every file under the game's media folder.

python tests/relativepaths/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    cp = os.pathsep.join([str(args.engine.resolve()), str(args.game / "projectzomboid.jar")])
    with TemporaryDirectory(prefix="relativepaths-") as tmp:
        classes = Path(tmp) / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        r = run([java, f"-Duser.home={tmp}", "-cp", os.pathsep.join([str(classes), cp]),
                 "com.pzoptimizer.RelativePathCheck"], cwd=str(args.game))
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())
