"""Verify the Build 42 lighting memos against the stock Java visibility paths."""
import argparse
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ("game", "jdk", "engine"):
        parser.add_argument("--" + flag, type=Path, required=True)
    args = parser.parse_args()
    java, javac, jar = (str(args.jdk / "bin" / name) for name in ("java", "javac", "jar"))
    cp = os.pathsep.join(map(str, (args.engine.resolve(), (args.game / "projectzomboid.jar").resolve())))
    src = Path(__file__).resolve().parent / "src"
    with TemporaryDirectory(prefix="pzo-lightingmemo-") as temp:
        work = Path(temp)
        classes = work / "classes"
        subprocess.run([javac, "--release", "17", "-cp", cp, "-d", str(classes),
                        *map(str, sorted(src.rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.LightingMemoAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        subprocess.run([jar, "cfm", str(agent), str(manifest), "-C", str(classes), "."], check=True)
        for batch in ("false", "true"):
            result = subprocess.run([java, "-Xverify:all", f"-Duser.home={work}",
                 "-Dpzo.lightMemo=true", "-Dpzo.sightMemo=true", "-Dpzo.sightMemo.prove=1",
                 f"-Dpzo.playerSightBatch={batch}", f"-javaagent:{agent}", "-cp",
                 os.pathsep.join((str(classes), cp)), "com.pzoptimizer.LightingMemoCheck"],
                 cwd=work, timeout=60)
            if result.returncode:
                return result.returncode
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
