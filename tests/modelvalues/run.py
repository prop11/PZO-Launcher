"""Offline check that PZOE keeping its per-model values only once (Ahri on) hands every reader the same values: the
instanced zombie batch's slots and the check that merges a zombie's identical layers. The game is never started.

python tests/modelvalues/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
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
    with TemporaryDirectory(prefix="modelvalues-") as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = sorted((repo / "src").rglob("*.java")) + sorted((repo / "pzoe" / "src").rglob("*.java")) + sorted((Path(__file__).parent / "src").resolve().rglob("*.java"))
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes", "-cp", os.pathsep.join(map(str, base)),
             "-d", str(classes), "@" + str(listing)], check=True)
        for ahri in ("true", "false"):
            code = run([java, "--enable-native-access=ALL-UNNAMED", f"-Duser.home={work}", f"-Dpzo.ahriGame={ahri}",
                        "-cp", os.pathsep.join(map(str, [classes, *base])), "com.pzoptimizer.pzoe.ModelValuesCheck"],
                       cwd=work, timeout=120).returncode
            if code:
                return code
        return 0


if __name__ == "__main__":
    sys.exit(main())
