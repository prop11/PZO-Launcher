"""Offline check of FastJavaCalls against the real game jar and the given mods' Lua.

python tests/fastjavacalls/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" \
    --engine bin <mod folder> [<mod folder> ...]

--engine is the compiled PZO classes (bin/ after build_all, or any folder javac wrote them to).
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
    parser.add_argument("mods", type=Path, nargs="*")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    game_jar = args.game / "projectzomboid.jar"
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    with TemporaryDirectory(prefix="fjc-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        cp = os.pathsep.join((str(game_jar), str(args.engine.resolve())))
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.FjcTestAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/FjcTestAgent.class",
             "-C", str(classes), "com/pzoptimizer/FjcTestAgent$1.class"], check=True)
        # Kahlua reads stdlib.lua from the working directory
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        extra = os.environ.get("FJC_JVM", "").split()
        result = run([java, f"-javaagent:{agent}", "-Xss4m", *extra, "-cp",
                      os.pathsep.join((str(classes), str(args.engine.resolve()), str(game_jar))),
                      "com.pzoptimizer.FjcCheck", str(game_jar), *map(str, args.mods)], cwd=work)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
