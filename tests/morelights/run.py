"""Offline check of More Character Lights: the game's own light picking with PZOE's hooks, then every light a character
has near it must reach the shaders once, whatever order the lighting library lists them in. The game is never started.

python tests/morelights/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    for flag in ("game", "jdk", "engine"):
        parser.add_argument("--" + flag, type=Path, required=True)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    javac, jar, java = (str(args.jdk / "bin" / command) for command in ("javac", "jar", "java"))
    base = [args.engine.resolve(), (args.game / "projectzomboid.jar").resolve()]
    with TemporaryDirectory(prefix="morelights-") as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = sorted((repo / "pzoe" / "src").rglob("*.java")) + sorted((Path(__file__).parent / "src").resolve().rglob("*.java"))
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes", "-cp", os.pathsep.join(map(str, base)),
             "-d", str(classes), "@" + str(listing)], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.pzoe.MoreLightsAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/pzoe/MoreLightsAgent.class"], check=True)
        return run([java, "-Xverify:all", "--enable-native-access=ALL-UNNAMED", f"-Duser.home={work}", f"-javaagent:{agent}",
                    "-cp", os.pathsep.join(map(str, [classes, *base])), "com.pzoptimizer.pzoe.MoreLightsCheck"],
                   cwd=work, timeout=120).returncode


if __name__ == "__main__":
    sys.exit(main())
