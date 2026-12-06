"""Offline check: AnimConditionMemo picks exactly the animation nodes stock does, on every state of the game's AnimSets.

python tests/animmemo/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    parser.add_argument("--engine", type=Path, required=True)
    parser.add_argument("--mod", type=Path, action="append", default=[], help="a mod's AnimSets folder, merged in as the game does")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    # The game's own jars (JAXB and friends) next to projectzomboid.jar
    game_cp = [str(args.game / "projectzomboid.jar")] + [str(p) for p in sorted(args.game.glob("*.jar")) if p.name != "projectzomboid.jar"]
    with TemporaryDirectory(prefix="animmemo-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, *game_cp]), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.AnimMemoAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/AnimMemoAgent.class",
             "-C", str(classes), "com/pzoptimizer/AnimMemoAgent$1.class"], check=True)
        result = run([java, f"-javaagent:{agent}", "-cp", os.pathsep.join([str(classes), engine, *game_cp]),
                      "com.pzoptimizer.AnimMemoCheck", str(args.game / "media" / "AnimSets"), *map(str, args.mod)], cwd=str(args.game))
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
