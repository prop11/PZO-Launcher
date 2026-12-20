"""Offline check of Ahri's character model pass in a hidden OpenGL window. The game is never started.

Builds the engine and PZOE from source into a temp folder, applies the model queue hook with a test agent, then checks
static, faded and skinned draws against the Build 42 shaders, the PZOE material adapter with the live PZOE Lua,
GL state restoration, draw pooling and error containment.

python tests/ahrimodel/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --pzoe-lua "C:/Users/alexw/Zomboid/Workshop/PZO_Enhancements/Contents/mods/PZOEnhancements/42/media/lua"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import shutil
import sys
import zipfile


def javac(jdk, classpath, dest, sources, release="17"):
    dest.mkdir(parents=True, exist_ok=True)
    listing = dest.parent / (dest.name + ".txt")
    listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
    r = run([str(jdk / "bin" / "javac"), "--release", release, "-nowarn", "-XDsuppressNotes", "-cp",
             os.pathsep.join(map(str, classpath)), "-d", str(dest), "@" + str(listing)], capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"javac failed for {dest.name}:\n{r.stdout}{r.stderr}")


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--pzoe-lua", type=Path, required=True, help="PZOEnhancements/42/media/lua")
    ap.add_argument("--stream", action="store_true", help="also time the character draw stream (StreamProbe)")
    ap.add_argument("--java-opt", action="append", default=[], help="extra JVM option for the probes")
    args = ap.parse_args()
    repo = Path(__file__).resolve().parents[2]
    here = Path(__file__).resolve().parent
    game_jar = args.game / "projectzomboid.jar"
    with TemporaryDirectory(prefix="ahrimodel-") as tmp:
        tmp = Path(tmp)
        engine = tmp / "engine"
        engine.mkdir()
        with zipfile.ZipFile(repo / "third_party" / "asm" / "pzo-asm-shaded.jar") as asm:
            asm.extractall(engine)
        javac(args.jdk, [game_jar, engine], engine, sorted((repo / "src").rglob("*.java")))
        pzoe = tmp / "pzoe"
        javac(args.jdk, [game_jar, engine], pzoe, sorted((repo / "pzoe" / "src").rglob("*.java")))
        shutil.copytree(repo / "pzoe" / "resources", pzoe, dirs_exist_ok=True)
        probes = tmp / "probes"
        javac(args.jdk, [game_jar, engine, pzoe], probes, sorted((here / "src").rglob("*.java")))
        # PzoeShaderCheck loads Kahlua's stdlib as a resource
        shutil.copy2(args.game / "stdlib.lbc", probes / "stdlib.lbc")
        agent = tmp / "probe-agent.jar"
        manifest = tmp / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.OpaqueProbeAgent\n", encoding="ascii")
        run([str(args.jdk / "bin" / "jar"), "-cfm", str(agent), str(manifest), "-C", str(probes),
             "com/pzoptimizer/OpaqueProbeAgent.class", "-C", str(probes), "com/pzoptimizer/OpaqueProbeAgent$1.class"],
            check=True)
        classpath = os.pathsep.join(map(str, [probes, engine, pzoe, game_jar]))
        java = args.game / "jre64" / "bin" / "java.exe"
        # The probes read media/shaders relative to the game folder, like the game does
        r = run([str(java), "--enable-native-access=ALL-UNNAMED", "-Xverify:all", "-javaagent:" + str(agent),
                 # Its own Zomboid folder: the real one has the player's log and shader cache
                 "-Duser.home=" + str(tmp / "home"),
                 *(["-Dpzo.ahriStream=true"] if args.stream else []), *args.java_opt,
                 "-cp", classpath, "com.pzoptimizer.OpaqueProbe", str(game_jar), str(args.pzoe_lua.resolve())],
                cwd=args.game)
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())
