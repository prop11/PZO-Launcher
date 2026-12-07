"""Offline check: MapCellCheck's patch applies to WorldMapVisited in each game jar, verifies, and answers exactly like
the stock hasFlags on random explored maps.

python tests/mapcell/run.py --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin --jar K:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar [--jar other.jar]
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    ap.add_argument("--jar", action="append", required=True)
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    engine = str(args.engine.resolve())
    code = 0
    for jar in args.jar:
        with TemporaryDirectory(prefix="mapcell-") as tmp:
            classes, stubs = Path(tmp) / "classes", Path(tmp) / "stubs"
            run([javac, "--release", "17", "-nowarn", "-d", str(stubs), *map(str, sorted((here / "stubs").rglob("*.java")))], check=True)
            run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, jar]), "-d", str(classes),
                 *map(str, sorted((here / "src").rglob("*.java")))], check=True)
            r = run([java, "-Xverify:all", "-cp", os.pathsep.join([str(classes), engine, jar]), "com.pzoptimizer.MapCellTest", jar, str(stubs)])
            code = code or r.returncode
    return code


if __name__ == "__main__":
    sys.exit(main())
