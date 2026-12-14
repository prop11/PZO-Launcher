"""Compare stock lookup behavior with the three Build 42 lookup hooks."""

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
    java, javac, jar = (str(args.jdk / "bin" / tool) for tool in ("java", "javac", "jar"))
    game_jar = args.game / "projectzomboid.jar"
    cp = os.pathsep.join(map(str, (args.engine.resolve(), game_jar.resolve())))
    with TemporaryDirectory(prefix="pzo-lookups-") as temp:
        work = Path(temp)
        src = Path(__file__).parent / "src"
        classes = work / "classes"
        subprocess.run([javac, "--release", "17", "-cp", cp, "-d", str(classes),
            *map(str, sorted(src.rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.LookupAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        subprocess.run([jar, "cfm", str(agent), str(manifest), "-C", str(classes), "."], check=True)
        results = []
        for enabled in ("false", "true"):
            run = subprocess.run([java, "-Xverify:all", f"-Duser.home={work}",
                f"-Dpzo.boneIndexLookup={enabled}", f"-Dpzo.shaderVectorLookup={enabled}",
                f"-Dpzo.ecsComponentLookup={enabled}", f"-javaagent:{agent}", "-cp",
                os.pathsep.join((str(classes), cp)), "com.pzoptimizer.LookupCheck", enabled],
                cwd=work, capture_output=True, text=True, timeout=60)
            if run.returncode:
                print(run.stdout + run.stderr)
                return run.returncode
            results.append(next(line for line in run.stdout.splitlines() if line.startswith("RESULT ")))
        if results[0] != results[1]:
            raise AssertionError(results)
        print("PASS: stock equality for bone indices, shader vectors and ECS components")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
