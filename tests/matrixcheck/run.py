"""Offline check: ModelViewCheckPatch applies to each game jar and verifies; MatrixCheck.same agrees with joml's equals.

python tests/matrixcheck/run.py --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin --jar K:/SteamLibrary/steamapps/common/ProjectZomboid/projectzomboid.jar [--jar other.jar]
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
        with TemporaryDirectory(prefix="mvcheck-") as tmp:
            run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, jar]), "-d", tmp,
                 *map(str, sorted((here / "src").rglob("*.java")))], check=True)
            r = run([java, "-Xverify:all", "-cp", os.pathsep.join([tmp, engine, jar]), "com.pzoptimizer.MatrixCheckTest", jar])
            code = code or r.returncode
    return code


if __name__ == "__main__":
    sys.exit(main())
