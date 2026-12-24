"""Offline check of Ahri's sprite buffers against a made-up driver: allocated once, a full card, a refused mapping, Intel
graphics, and the size setting. The game is never started and no window opens.

python tests/spritebuffers/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys
import zipfile


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    for flag in ("game", "jdk", "engine"):
        parser.add_argument("--" + flag, type=Path, required=True)
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / command) for command in ("javac", "java"))
    engine = str(args.engine.resolve())
    with TemporaryDirectory(prefix="spritebuffers-") as temp:
        work = Path(temp)
        fake, classes = work / "fake", work / "classes"
        # Classes beside signed ones in the same package are refused, so this runs on an unsigned copy
        jar = work / "game.jar"
        with zipfile.ZipFile(args.game / "projectzomboid.jar") as src, zipfile.ZipFile(jar, "w") as dst:
            for item in src.infolist():
                upper = item.filename.upper()
                if not (upper.startswith("META-INF/") and upper.endswith((".SF", ".RSA", ".DSA", ".EC"))):
                    dst.writestr(item, src.read(item))
        run([javac, "--release", "17", "-d", str(fake), *map(str, sorted((here / "fakegl").rglob("*.java")))], check=True)
        cp = os.pathsep.join(map(str, [fake, classes, engine, jar]))
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        home = work / "home"
        (home / "Zomboid" / "Lua").mkdir(parents=True)
        command = [java, "--enable-native-access=ALL-UNNAMED", f"-Duser.home={home}", "-Xverify:all", "-cp", cp]
        run([*command, "com.pzoptimizer.WriteBufferObject", str(classes)], cwd=work, check=True, timeout=120)
        for case in ("once", "full-at-start", "map-refused", "intel", "stand-down", "wait-failed", "sizes", "saved"):
            code = run([*command, "com.pzoptimizer.SpriteBuffersCheck", case], cwd=work, timeout=120).returncode
            if code:
                return code
    return 0


if __name__ == "__main__":
    sys.exit(main())
