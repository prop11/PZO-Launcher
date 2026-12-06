"""Offline check: LampLightCheck gives Stack.contains' answers, and the LightingJNI / KahluaThread patches verify.

python tests/lamplights/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    game_cp = [str(args.game / "projectzomboid.jar")] + [str(p) for p in sorted(args.game.glob("*.jar")) if p.name != "projectzomboid.jar"]
    with TemporaryDirectory(prefix="lamplights-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, *game_cp]), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.LampAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/LampAgent.class",
             "-C", str(classes), "com/pzoptimizer/LampAgent$1.class"], check=True)
        # Kahlua reads stdlib.lua from the working directory
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        result = run([java, f"-javaagent:{agent}", "-Xss4m", "-cp", os.pathsep.join([str(classes), engine, *game_cp]),
                      "com.pzoptimizer.LampCheck"], cwd=work)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
