"""Offline check: the see-through tile pass prepared on the workers draws exactly what stock draws.

python tests/tilepass/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    ap.add_argument("--frames", type=int, default=900)
    ap.add_argument("--asm", type=Path, default=Path(__file__).resolve().parents[2] / "third_party" / "asm" / "pzo-asm-shaded.jar",
                    help="shaded ASM, needed when --engine is a fresh javac output rather than bin")
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    # The game folder's own copy of the engine would win over the one under test
    game_cp = [str(args.game / "projectzomboid.jar")] + [str(p) for p in sorted(args.game.glob("*.jar"))
                                                        if p.name != "projectzomboid.jar" and not p.name.startswith("PZO")]
    cp = os.pathsep.join([str(args.engine.resolve()), str(args.asm), *game_cp])
    with TemporaryDirectory(prefix="tilepass-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes), *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.TilePassAgent\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/TilePassAgent.class",
             "-C", str(classes), "com/pzoptimizer/TilePassAgent$1.class"], check=True)
        # The sort patch changes the same method, and can be off
        return max(run([java, "-Xverify:all", f"-Duser.home={tmp}", f"-Dpzo.testTileFrames={args.frames}", "-Dpzo.drawPlan=true", "-Dpzo.drawPlan.backoff=off", f"-javaagent:{agent}={sort}", "-cp", os.pathsep.join([str(classes), cp]),
                        "com.pzoptimizer.TilePassCheck"], cwd=work).returncode for sort in ("sort", "nosort"))


if __name__ == "__main__":
    sys.exit(main())
