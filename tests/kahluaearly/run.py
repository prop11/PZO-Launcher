"""Offline check: KahluaThread loaded before PZO's agent (ZombieBuddy order) still gets the lookup cache and LuaJit.

python tests/kahluaearly/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from shutil import copy2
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
    game_jar = args.game / "projectzomboid.jar"
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    with TemporaryDirectory(prefix="kahluaearly-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join((str(game_jar), engine)), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.EarlyAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/EarlyAgent.class",
             "-C", str(classes), "com/pzoptimizer/EarlyAgent$1.class"], check=True)
        # Kahlua reads stdlib.lua from the working directory
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        result = run([java, f"-javaagent:{agent}", "-Xss4m", "-Dpzo.luajit.sampleUs=100", "-Dpzo.luajit.windowMs=10", *os.environ.get("KE_JVM", "").split(), "-cp",
                      os.pathsep.join((str(classes), engine, str(game_jar))), "com.pzoptimizer.EarlyCheck"], cwd=work)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
