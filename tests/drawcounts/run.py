"""Offline check: ModelDrawCounts clears the model draw counts like stock, skips empty clears, shrinks an oversized
table, and patches the game's SpriteRenderer$RingBuffer.render.

python tests/drawcounts/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    with TemporaryDirectory(prefix="drawcounts-") as tmp:
        classes = Path(tmp) / "classes"
        cp = [str(classes), str(args.engine.resolve()), str(args.game / "projectzomboid.jar")]
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join(cp[1:]), "-d", str(classes),
             *map(str, (here / "src").rglob("*.java"))], check=True)
        done = run([java, "-cp", os.pathsep.join(cp), "com.pzoptimizer.DrawCountsCheck", str(args.game / "projectzomboid.jar")],
                   capture_output=True, text=True)
        print(done.stdout.strip())
        if done.returncode:
            sys.exit("FAIL\n" + done.stderr[-3000:])
    return 0


if __name__ == "__main__":
    sys.exit(main())
