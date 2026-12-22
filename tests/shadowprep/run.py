"""Offline check: AhriShadowPrep matches stock FBORenderShadows.addShadow/renderMain bit-for-bit
across flat and N/S/W/E sloped squares, multi-level compaction, sequential and FrameWorkers parallel
batches, plus standalone and stacked bytecode verification and pin rejection.

python tests/shadowprep/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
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
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    game_cp = [
        str(repo / "third_party" / "asm" / "pzo-asm-shaded.jar"),
        str((args.game / "projectzomboid.jar").resolve()),
    ] + [str(p) for p in sorted(args.game.glob("*.jar"))
         if p.name not in ("projectzomboid.jar", "PZOptimEngine.jar", "PZOServerEngine.jar")]

    with TemporaryDirectory(prefix="shadowprep-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = sorted((repo / "src").rglob("*.java")) + sorted((here / "src").rglob("*.java"))
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes",
             "-cp", os.pathsep.join(game_cp), "-d", str(classes), "@" + str(listing)], check=True)
        done = run([java, "--enable-native-access=ALL-UNNAMED",
                    "-Dpzo.ahriRenderer=true", "-Dpzo.ahriGame=true",
                    "-cp", os.pathsep.join([str(classes), *game_cp]),
                    "com.pzoptimizer.ShadowPrepCheck", str((args.game / "projectzomboid.jar").resolve())],
                   cwd=work, timeout=120)
        return done.returncode


if __name__ == "__main__":
    sys.exit(main())
