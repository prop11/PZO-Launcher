"""Offline Build 42 character model preparation and enqueue check."""

from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    args = parser.parse_args()
    classpath = os.pathsep.join(map(str, (args.engine.resolve(), (args.game / "projectzomboid.jar").resolve())))
    javac, jar, java = (str(args.jdk / "bin" / command) for command in ("javac", "jar", "java"))
    with TemporaryDirectory(prefix="charprep-") as temp:
        work = Path(temp)
        classes = work / "classes"
        src = Path(__file__).resolve().parent / "src"
        run([javac, "--release", "17", "-cp", classpath, "-d", str(classes),
             *map(str, sorted(src.rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.CharPrepCheck\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar, "cfm", str(agent), str(manifest), "-C", str(classes), "."], check=True)
        return run([java, "-Xverify:all", "--enable-native-access=ALL-UNNAMED",
                    f"-Duser.home={work}", "-Dpzo.zombieModelBatch=true", "-Dpzo.charDrawPrep=true", "-Dpzo.drawPlan=true",
                    f"-javaagent:{agent}", "-cp",
                    os.pathsep.join((str(classes), classpath)), "com.pzoptimizer.CharPrepCheck"],
                   cwd=work, timeout=60).returncode


if __name__ == "__main__":
    sys.exit(main())
