"""Offline check of three load patches: zombie density noise gives stock's answers, the file queue starts 64 tasks
per update while loading, and the loading thread's hook sits right before its asset wait.

python tests/loadqueue/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile
import os
import sys

PACKAGES = ("zombie/iso/worldgen/zombie/", "zombie/fileSystem/", "zombie/gameStates/")


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    parser.add_argument("--keep", type=Path, help="also copy the patched classes here")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    game_cp = [str(p) for p in sorted(args.game.glob("*.jar")) if p.name not in ("PZOptimEngine.jar", "ZombieBuddy.jar")]
    with TemporaryDirectory(prefix="loadqueue-") as tmp:
        work = Path(tmp)
        classes, stock, patched = work / "classes", work / "stock", work / "patched"
        base = [str(classes), str(args.engine.resolve()), *game_cp]
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join(base[1:]), "-d", str(classes),
             *map(str, (here / "src").rglob("*.java"))], check=True)
        with ZipFile(args.game / "projectzomboid.jar") as jar:
            for entry in jar.namelist():
                # The game jar is signed, so a patched class needs its whole package beside it
                if entry.endswith(".class") and entry.startswith(PACKAGES):
                    jar.extract(entry, stock)
                    jar.extract(entry, patched)

        def check(cp, *what):
            done = run([java, "-Xmx2g", f"-Duser.home={work}", "-cp", os.pathsep.join(cp), "com.pzoptimizer.LoadQueueCheck",
                        *map(str, what)], cwd=work, capture_output=True, text=True, timeout=300)
            print(done.stdout.strip())
            if done.returncode:
                sys.exit("FAIL\n" + done.stdout[-3000:] + done.stderr[-3000:])
            return [line for line in done.stdout.splitlines() if line.startswith("DIGEST")]

        check(base, "patch", stock, patched)
        if args.keep:
            import shutil
            shutil.copytree(patched, args.keep, dirs_exist_ok=True)
        a = check([str(stock), *base], "noise")
        b = check([str(patched), *base], "noise")
        if not a or a != b:
            sys.exit("FAIL: noise answers differ")
        check([str(stock), *base], "queue", 16)
        check([str(patched), *base], "queue", 64)
        print("PASS: same noise, 64 file tasks in flight while loading, hook before the asset wait")
    return 0


if __name__ == "__main__":
    sys.exit(main())
