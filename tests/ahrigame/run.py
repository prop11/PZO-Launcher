"""Offline check that the Ahri card governs its game thread options, with the saved settings on and off, and that the
Lua settings list names the same options. The game is never started.

python tests/ahrigame/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --pzo-lua "<MPOptimiser>/42/media/lua"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import json
import os
import re
import sys


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    for flag in ("game", "jdk"):
        parser.add_argument("--" + flag, type=Path, required=True)
    parser.add_argument("--pzo-lua", type=Path, required=True)
    args = parser.parse_args()
    repo = Path(__file__).resolve().parents[2]
    javac, java = (str(args.jdk / "bin" / command) for command in ("javac", "java"))
    base = [repo / "third_party" / "asm" / "pzo-asm-shaded.jar", (args.game / "projectzomboid.jar").resolve()]
    with TemporaryDirectory(prefix="ahrigame-") as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        listing = work / "sources.txt"
        sources = sorted((repo / "src").rglob("*.java")) + sorted((Path(__file__).parent / "src").resolve().rglob("*.java"))
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        run([javac, "--release", "17", "-nowarn", "-XDsuppressNotes", "-cp", os.pathsep.join(map(str, base)),
             "-d", str(classes), "@" + str(listing)], check=True)
        check_lua(repo, args.pzo_lua)
        options = re.findall(r'^    [A-Z_0-9]+\("(\w+)", "', (repo / "src/com/pzoptimizer/LaunchOptimization.java").read_text(), re.M)
        for ahri in (True, False):
            for cards in (True, False):
                home = work / f"home-{ahri}-{cards}"
                lua = home / "Zomboid" / "Lua"
                lua.mkdir(parents=True)
                saved = {"JVM_" + name: cards for name in options}
                saved["JVM_AhriRenderer"] = ahri
                (lua / "pzo_config.json").write_text(json.dumps({"launch_optimizations": saved}), encoding="utf-8")
                code = run([java, "--enable-native-access=ALL-UNNAMED", f"-Duser.home={home}",
                            "-cp", os.pathsep.join(map(str, [classes, *base])), "com.pzoptimizer.AhriGameCheck",
                            str(ahri).lower(), str(cards).lower()], cwd=work, timeout=120).returncode
                if code:
                    return code
        return 0


def check_lua(repo, lua):
    engine = (repo / "src/com/pzoptimizer/AhriGame.java").read_text()
    launch = (repo / "src/com/pzoptimizer/LaunchOptimization.java").read_text()
    names = dict(re.findall(r'^    ([A-Z_0-9]+)\("(\w+)", "', launch, re.M))

    def listed(live, method):
        keys = set(re.findall(r'"(JVM_\w+)"', re.search(live + r" = Set\.of\((.*?)\);", engine, re.S)[1]))
        cases = re.search(r"boolean " + method + r"\(\) \{.*?case (.*?) -> true", launch, re.S)[1]
        return keys | {"JVM_" + names[c.strip()] for c in cases.split(",")}

    registry = (lua / "client/MPOptim_SettingsRegistry.lua").read_text(encoding="utf-8")
    folded = set(re.search(r"partOfAhri = \{\}.*?\[\[(.*?)\]\]", registry, re.S)[1].split())
    needs = set(re.findall(r'key = "(JVM_\w+)", requires = "JVM_AhriRenderer"', registry))
    assert folded == listed("FOLLOWS", "followsAhriGame"), folded ^ listed("FOLLOWS", "followsAhriGame")
    assert needs == listed("NEEDS", "needsAhriGame"), needs ^ listed("NEEDS", "needsAhriGame")
    print(f"settings list matches the engine: {len(folded)} follow Ahri, {len(needs)} keep a card that needs it")


if __name__ == "__main__":
    sys.exit(main())
