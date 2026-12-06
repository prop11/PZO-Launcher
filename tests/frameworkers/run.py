"""Offline check of the job system, and of the puddle walk that runs on it against the game's own puddle packing.

python tests/frameworkers/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--jar", type=Path, help="projectzomboid.jar of another build")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    root = here.parents[1]
    jar = args.jar or args.game / "projectzomboid.jar"
    cp = os.pathsep.join(map(str, (jar, root / "third_party" / "asm" / "pzo-asm-shaded.jar")))
    # The game's own Java, so timings mean something
    java = next(p for p in (args.game / "jre64" / "bin" / "java.exe", args.jdk / "bin" / "java.exe", args.jdk / "bin" / "java") if p.is_file())
    with TemporaryDirectory(prefix="pzo-jobs-") as tmp:
        sources = Path(tmp) / "sources.txt"
        files = sorted((root / "src").rglob("*.java")) + sorted(here.glob("*.java"))
        sources.write_text("\n".join(f'"{p.as_posix()}"' for p in files), encoding="utf-8")
        run([str(args.jdk / "bin" / "javac"), "--release", "17", "-nowarn", "-cp", cp, "-d", tmp, f"@{sources}"], check=True)
        # The core count comes from these, so the test gets as many workers as the game does
        ffm = [str(p) for p in (root / "src-ffm").rglob("*.java")]
        run([str(args.jdk / "bin" / "javac"), "--release", "22", "-nowarn", "-cp", os.pathsep.join((tmp, cp)), "-d", tmp, *ffm], check=True)
        for check in ("JobsCheck", "PuddleCheck"):
            run([str(java), f"-Duser.home={tmp}", "-Xms1g", "-Xmx4g", "-XX:+UseShenandoahGC", "-XX:+UnlockExperimentalVMOptions",
                 "-XX:ShenandoahGCMode=generational", "--enable-native-access=ALL-UNNAMED",
                 "-cp", os.pathsep.join((tmp, cp)), f"com.pzoptimizer.{check}"], cwd=tmp, check=True, timeout=300)


if __name__ == "__main__":
    main()
