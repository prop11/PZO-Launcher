"""Offline check: a game class loaded during another class's transform runs stock, and the missed class sweep patches it.

python tests/missedclasses/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    cp = os.pathsep.join([str(args.engine.resolve()), str(args.game / "projectzomboid.jar")])
    with TemporaryDirectory(prefix="missedclasses-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes), *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.MissedAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/MissedAgent.class",
             "-C", str(classes), "com/pzoptimizer/MissedAgent$1.class"], check=True)
        r = run([java, f"-javaagent:{agent}", f"-Duser.home={tmp}", "-cp", os.pathsep.join([str(classes), cp]),
                 "com.pzoptimizer.MissedAgent"])
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())
