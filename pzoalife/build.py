from argparse import ArgumentParser
from pathlib import Path
from shutil import copy2, copytree, which
from subprocess import run
from tempfile import TemporaryDirectory
import os


def main():
    parser = ArgumentParser(description="Build and stage the PZOAmodOptim companion.")
    parser.add_argument("--game-jar", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True, help="Built PZO engine jar or classes directory")
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="Workshop item staging directory")
    parser.add_argument("--alife", type=Path,
                        help="A-Life version folder (e.g. .../ProjectALifeNPCs/42.20): run the parity check against it first")
    args = parser.parse_args()

    root = Path(__file__).resolve().parent
    sources = sorted((root / "src").rglob("*.java"))
    with TemporaryDirectory(prefix="pzoalife-") as temporary:
        work = Path(temporary)
        classes = work / "classes"
        item = work / "workshop"
        copytree(root / "workshop", item)
        mod = item / "Contents/mods/PZOAmodOptim"
        (mod / "common").mkdir(exist_ok=True)
        jar = mod / "42/pzoalife/PZOAmodOptim.jar"
        jar.parent.mkdir()
        classpath = os.pathsep.join((str(args.game_jar.resolve()), str(args.engine.resolve())))
        javac = which(str(args.jdk / "bin/javac"))
        jar_tool = which(str(args.jdk / "bin/jar"))
        if not javac or not jar_tool:
            parser.error("--jdk must point to a JDK containing javac and jar")
        run([javac, "--release", "17", "-cp", classpath, "-d", classes, *sources], check=True)
        if args.alife:
            # Kahlua loads stdlib.lua from the working directory, so the check runs next to a copy of it
            tests = work / "tests"
            copy2(args.game_jar.resolve().parent / "stdlib.lua", work / "stdlib.lua")
            run([javac, "--release", "17", "-cp", os.pathsep.join((classpath, str(classes))), "-d", tests,
                 *sorted((root / "test").glob("*.java"))], check=True)
            bootstrap = root / "workshop/Contents/mods/PZOAmodOptim/42/media/lua/shared/PZOAmodOptim.lua"
            java = which(str(args.jdk / "bin/java"))
            run([java, "-cp", os.pathsep.join((str(tests), str(classes), classpath)), "com.pzoptimizer.alife.ParityCheck",
                 str(args.alife.resolve()), str(bootstrap)], check=True, cwd=work)
        run([jar_tool, "cfm", jar, root / "MANIFEST.MF", "-C", classes, "."], check=True)
        copytree(item, args.output, dirs_exist_ok=True)
    print(f"Staged PZOAmodOptim at {args.output.resolve()}")


if __name__ == "__main__":
    main()
