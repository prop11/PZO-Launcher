"""Offline check: on a server PZO only touches Lua from the LuaManager.init hook, never from its own thread.

python tests/serverlua/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import PIPE, STDOUT, Popen, run
from tempfile import TemporaryDirectory
from shutil import copy
import os
import sys
import zipfile


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    engine = str(args.engine.resolve())
    jar = str(args.game / "projectzomboid.jar")
    others = [str(p) for p in sorted(args.game.glob("*.jar")) if p.name not in ("projectzomboid.jar", "PZOptimEngine.jar", "PZOServerEngine.jar")]
    with TemporaryDirectory(prefix="serverlua-") as tmp:
        classes = Path(tmp) / "classes"
        # A patched class beside signed ones in its package is refused, so the check runs on an unsigned copy
        unsigned = Path(tmp) / "projectzomboid-unsigned.jar"
        with zipfile.ZipFile(jar) as src, zipfile.ZipFile(unsigned, "w", zipfile.ZIP_DEFLATED) as dst:
            for item in src.infolist():
                n = item.filename.upper()
                if n.startswith("META-INF/") and n.endswith((".SF", ".RSA", ".DSA", ".EC")):
                    continue
                dst.writestr(item, src.read(item))
        jar = str(unsigned)
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join([engine, jar]), "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        # PZOLogger rotates Zomboid/Lua/pzo_engine.log on start; a temp home keeps the last game session's log intact
        cp = os.pathsep.join([str(classes), engine, jar, *others])
        # One JVM per kind of process, side by side
        cases = [("dedicated", ["-Dpzo.server=1"]), ("hosted", ["-Dpzo.coopServer=1"]), ("unknown", []), ("client", [])]
        procs = []
        for name, flags in cases:
            home = Path(tmp) / name
            home.mkdir()
            # Kahlua reads its library from the working folder
            for lua in args.game.glob("*.lua"):
                copy(lua, home)
            procs.append((name, Popen([java, f"-Duser.home={home}", *flags, "-cp", cp, "com.pzoptimizer.ServerLuaTest", name],
                                      stdout=PIPE, stderr=STDOUT, text=True, cwd=home)))
        failed = 0
        for name, p in procs:
            out, _ = p.communicate(timeout=120)
            print(out if p.returncode else "\n".join(line for line in out.splitlines() if line.startswith("OK")))
            failed += p.returncode != 0
        return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
