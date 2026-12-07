"""Offline check: LuaCost (the profiler hook in KahluaThread) through an early-loaded, retransformed KahluaThread,
the stack sampler and its flame graph export, then the profiler's patches against each game jar (-Xverify:all).

python tests/luacost/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin [--jar other/projectzomboid.jar]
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
    parser.add_argument("--jar", action="append", default=[], help="another game jar for the patch check (e.g. 42.22)")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    game_jar = args.game / "projectzomboid.jar"
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    with TemporaryDirectory(prefix="luacost-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join((str(game_jar), engine)), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.CostAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/CostAgent.class",
             "-C", str(classes), "com/pzoptimizer/CostAgent$1.class"], check=True)
        # Kahlua reads stdlib.lua from the working directory
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        code = run([java, f"-javaagent:{agent}", "-Xss4m", "-Dpzo.luajit.sampleUs=100", "-Dpzo.luajit.windowMs=10", *os.environ.get("KE_JVM", "").split(), "-cp",
                    os.pathsep.join((str(classes), engine, str(game_jar))), "com.pzoptimizer.CostCheck"], cwd=work).returncode
        for jar in [str(game_jar), *args.jar]:
            r = run([java, "-Xverify:all", "-cp", os.pathsep.join((str(classes), engine, jar)), "com.pzoptimizer.PatchApply", jar], cwd=work)
            code = code or r.returncode
    return code


if __name__ == "__main__":
    sys.exit(main())
