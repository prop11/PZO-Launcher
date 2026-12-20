"""Offline check: FastMips builds exactly the mipmaps stock ImageData builds, on made-up images and real pack pages.

python tests/fastmips/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
from zipfile import ZipFile
import os
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    parser.add_argument("--pages", type=int, default=30)
    parser.add_argument("--java", help="another java.exe to run with, like the game's own")
    parser.add_argument("--java-opt", action="append", default=[])
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    src = here.parents[1] / "src" / "com" / "pzoptimizer"
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    java = args.java or java
    game_cp = [str(p) for p in sorted(args.game.glob("*.jar")) if p.name not in ("PZOptimEngine.jar", "ZombieBuddy.jar")]
    name = "zombie/core/textures/ImageData.class"
    pack = args.game / "media" / "texturepacks" / "Tiles2x.pack"
    with TemporaryDirectory(prefix="fastmips-") as tmp:
        work = Path(tmp)
        classes, patched = work / "classes", work / "patched"
        base = [str(classes), str(args.engine.resolve()), *game_cp]
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join(base[1:]), "-d", str(classes), str(src / "FastMips.java"),
             str(src / "FastMipsPatch.java"), *map(str, (here / "src").rglob("*.java"))], check=True)
        with ZipFile(args.game / "projectzomboid.jar") as jar:
            (work / "ImageData.class").write_bytes(jar.read(name))
            # The game jar is signed, so the patched class needs its whole package beside it
            for entry in jar.namelist():
                if entry.startswith("zombie/core/textures/") and entry.endswith(".class"):
                    jar.extract(entry, patched)

        def check(cp, *what):
            done = run([java, "-Xmx4g", *args.java_opt, f"-Duser.home={work}", f"-Djava.library.path={args.game / 'win64'}", "-cp", os.pathsep.join(cp),
                        "com.pzoptimizer.FastMipsCheck", *map(str, what)], cwd=work, capture_output=True, text=True)
            if done.returncode:
                sys.exit(done.stdout[-3000:] + done.stderr[-3000:])
            print(done.stdout.strip())
            return [line for line in done.stdout.splitlines() if line.startswith("DIGEST")]

        check(base, "patch", work / "ImageData.class", patched / name)
        stock = check(base, "digest", pack, args.pages)
        fast = check([str(patched), *base], "digest", pack, args.pages)
        if not stock or stock != fast:
            sys.exit("FAIL: the mipmaps differ")
        print("PASS: same pixels")
    return 0


if __name__ == "__main__":
    sys.exit(main())
