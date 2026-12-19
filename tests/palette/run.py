"""Offline check: the matrix palette loops rewritten by PalettePatch copy exactly what the stock loops do.

python tests/palette/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    src = here.parents[1] / "src" / "com" / "pzoptimizer"
    game_cp = [str(args.game / "projectzomboid.jar")] + [str(p) for p in sorted(args.game.glob("*.jar")) if p.name != "projectzomboid.jar"]
    with TemporaryDirectory(prefix="palette-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, *game_cp]), "-d", str(classes),
             str(src / "PaletteBuffers.java"), str(src / "PalettePatch.java"),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.PaletteAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/PaletteAgent.class",
             "-C", str(classes), "com/pzoptimizer/PaletteAgent$1.class"], check=True)
        result = run([java, f"-javaagent:{agent}", "-Xss4m", "-cp", os.pathsep.join([str(classes), engine, *game_cp]),
                      "com.pzoptimizer.PaletteCheck"], cwd=work)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
