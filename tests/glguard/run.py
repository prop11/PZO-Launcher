"""Offline check that no PZOE code can reach a GL 3+ function without asking GlSupport.modern() first. On macOS (OpenGL
2.1) such a call ends the game. The game is never started.

python tests/glguard/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    for flag in ("game", "jdk"):
        parser.add_argument("--" + flag, type=Path, required=True)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    javac, java = (str(args.jdk / "bin" / command) for command in ("javac", "java"))
    base = [repo / "third_party" / "asm" / "pzo-asm-shaded.jar", (args.game / "projectzomboid.jar").resolve()]
    with TemporaryDirectory(prefix="glguard-") as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = [p for d in (repo / "src", repo / "pzoe" / "src", Path(__file__).parent.resolve() / "src") for p in sorted(d.rglob("*.java"))]
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes", "-cp", os.pathsep.join(map(str, base)),
             "-d", str(classes), "@" + str(listing)], check=True)
        return run([java, "-cp", os.pathsep.join(map(str, [classes, *base])), "GlGuardCheck", str(classes)], timeout=120).returncode


if __name__ == "__main__":
    sys.exit(main())
