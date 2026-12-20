"""Offline check of the load-time helpers: disk cache, jar walk, remembered paths and the loading hooks.

python tests/startup/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin --workshop "K:/SteamLibrary/steamapps/workshop/content/108600"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    for flag in ("game", "jdk", "engine", "workshop"):
        parser.add_argument("--" + flag, type=Path, required=True)
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    cp = [str(args.engine.resolve()), *(str(p) for p in sorted(args.game.glob("*.jar")) if p.name not in ("PZOptimEngine.jar", "ZombieBuddy.jar"))]
    with TemporaryDirectory(prefix="startup-", ignore_cleanup_errors=True) as tmp:
        work = Path(tmp)
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join(cp), "-d", str(work / "classes"),
             *map(str, (here / "src").rglob("*.java"))], check=True)
        return run([java, f"-Duser.home={work}", "-Dpzo.zombieFramePalette=true", "-cp", os.pathsep.join([str(work / "classes"), *cp]),
                    "com.pzoptimizer.StartupCheck", str(args.workshop)], cwd=work).returncode


if __name__ == "__main__":
    sys.exit(main())
