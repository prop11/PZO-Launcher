from argparse import ArgumentParser
import os
from pathlib import Path
from shutil import copy2, copytree, which
from subprocess import run
from tempfile import TemporaryDirectory


def main():
    parser = ArgumentParser(description="Build and stage the PZO Hordes companion.")
    parser.add_argument("--game-jar", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True, help="Built PZO engine jar or classes directory")
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True, help="Workshop item staging directory")
    parser.add_argument("--verify", action="store_true", help="Run the offline Java and Kahlua checks")
    args = parser.parse_args()

    def jdk_tool(name):
        executable = which(str(args.jdk.resolve() / "bin" / name))
        if not executable:
            parser.error(f"JDK tool {name} not found under {args.jdk}")
        return executable

    root = Path(__file__).resolve().parent
    sources = sorted((root / "src").rglob("*.java"))
    classpath = os.pathsep.join((str(args.game_jar.resolve()), str(args.engine.resolve())))
    javac = jdk_tool("javac")

    with TemporaryDirectory(prefix="pzo-hordes-") as temporary:
        work = Path(temporary)
        classes = work / "classes"
        item = work / "workshop"
        copytree(root / "workshop", item)
        mod = item / "Contents/mods/PZOHordes"
        (mod / "common").mkdir(exist_ok=True)
        media = mod / "42/media"
        jar = mod / "42/pzohordes/PZOHordes.jar"
        jar.parent.mkdir()

        run([javac, "--release", "17", "-cp", classpath, "-d", classes, *sources], check=True)
        run([jdk_tool("jar"), "cfm", jar, root / "MANIFEST.MF", "-C", classes, "."], check=True)
        if args.verify:
            tests = work / "tests"
            test_classpath = os.pathsep.join((classpath, str(jar)))
            copy2(args.game_jar.resolve().with_name("stdlib.lua"), work / "stdlib.lua")
            run([javac, "--release", "17", "-cp", test_classpath, "-d", tests,
                 *sorted((root / "test").glob("*.java"))], check=True)
            runtime_classpath = os.pathsep.join((str(tests), test_classpath))
            run([jdk_tool("java"), "-Xverify:all", "-cp", runtime_classpath, "com.pzoptimizer.hordes.OfflineCheck",
                 str(media / "lua/shared/PZOHordes.lua"), str(media / "sandbox-options.txt")], cwd=work, check=True)

        copytree(item, args.output, dirs_exist_ok=True)
    print(f"Staged PZO Hordes at {args.output.resolve()}")


if __name__ == "__main__":
    main()
