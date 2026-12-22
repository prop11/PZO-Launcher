"""Offline check for Ahri Game Steps 3.5/3.6/4:
- RainSplashGovernor (IsoChunkLevel update + render parity & exterior filter)
- AhriPreDrawChecksPatch (FBORenderCell checkTreeTranslucency pin, stacking, rejection)
- AhriSimPrep (parallel CrowdEdgeMemo pre-warm & parallel IsoCell.updateZombieVocals ordered parity)

python tests/ahrisim/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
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
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    game_cp = [
        str(repo / "third_party" / "asm" / "pzo-asm-shaded.jar"),
        str((args.game / "projectzomboid.jar").resolve()),
    ] + [str(p) for p in sorted(args.game.glob("*.jar"))
         if p.name not in ("projectzomboid.jar", "PZOptimEngine.jar", "PZOServerEngine.jar")]

    with TemporaryDirectory(prefix="ahrisim-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = sorted((repo / "src").rglob("*.java")) + sorted((here / "src").rglob("*.java"))
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes",
             "-cp", os.pathsep.join(game_cp), "-d", str(classes), "@" + str(listing)], check=True)
        agent = work / "vocal-agent.jar"
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.AhriSimCheckAgent\n", encoding="ascii")
        run([str(args.jdk / "bin" / "jar"), "-cfm", str(agent), str(manifest), "-C", str(classes),
             "com/pzoptimizer/AhriSimCheckAgent.class", "-C", str(classes),
             "com/pzoptimizer/AhriSimCheckAgent$1.class"], check=True)
        done = run([java, "--enable-native-access=ALL-UNNAMED",
                    "-javaagent:" + str(agent),
                    "-Dpzo.ahriRenderer=true", "-Dpzo.ahriGame=true",
                    "-cp", os.pathsep.join([str(classes), *game_cp]),
                    "com.pzoptimizer.AhriSimCheck", str((args.game / "projectzomboid.jar").resolve())],
                   cwd=args.game, timeout=120)
        return done.returncode


if __name__ == "__main__":
    sys.exit(main())
