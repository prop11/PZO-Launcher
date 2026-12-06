"""Offline check: the frame capture patch verifies, and framediff.py finds exactly the differences planted in synthetic frames.

python tests/framecapture/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run, PIPE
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
    bad = 0
    with TemporaryDirectory(prefix="framecapture-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, *game_cp]), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.CaptureAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/CaptureAgent.class",
             "-C", str(classes), "com/pzoptimizer/CaptureAgent$1.class"], check=True)
        frames = work / "frames"
        r = run([java, f"-javaagent:{agent}", "-cp", os.pathsep.join([str(classes), engine, *game_cp]),
                 "com.pzoptimizer.CaptureCheck", str(frames)], cwd=work, stdout=PIPE, text=True)
        print("\n".join(l for l in r.stdout.splitlines() if not l.startswith("[20")))
        bad += r.returncode != 0
        diff = [sys.executable, str(here / "framediff.py")]
        cases = [("a", "b", 0, "SAME"), ("a", "changed", 1, "col0"), ("a", "missing", 1, "3000 draws vs 2999")]
        for x, y, want_code, want_text in cases:
            d = run([*diff, str(frames / f"{x}.pzof.gz"), str(frames / f"{y}.pzof.gz")], stdout=PIPE, text=True)
            ok = d.returncode == want_code and want_text in d.stdout
            print(("ok   " if ok else "FAIL ") + f"framediff {x} vs {y}: exit {d.returncode}, expects '{want_text}'")
            if not ok:
                print(d.stdout)
            bad += not ok
        s = run([*diff, "--summary", str(frames / "a.pzof.gz")], stdout=PIPE, text=True)
        ok = s.returncode == 0 and "world: 3000 draws" in s.stdout
        print(("ok   " if ok else "FAIL ") + "framediff --summary reads the file")
        bad += not ok
    print("PASS" if bad == 0 else f"{bad} failed")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
