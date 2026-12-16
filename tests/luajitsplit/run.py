"""Offline check: LuaJit keeps every generated method small enough for HotSpot to JIT-compile, with stock results.

python tests/luajitsplit/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin [--alife <ProjectALifeNPCs/42.20>] [--speed]

Parity runs at the default piece size and two small ones (so nearly everything is cut, loops included), each with
-XX:+PrintCompilation; any compiled-Lua method HotSpot refuses to compile fails the check. --alife compiles and
verifies every function of A-Life's Lua. --speed times compiled against interpreted.
"""
from argparse import ArgumentParser
from pathlib import Path
from shutil import copy2
from subprocess import run, PIPE
from tempfile import TemporaryDirectory
import os
import re
import sys

KAHLUA_EARLY = Path(__file__).resolve().parent.parent / "kahluaearly" / "src" / "com" / "pzoptimizer" / "EarlyAgent.java"
# The hot-function sampler with 10 ms windows, so the rounds get compiled part way through
SHORT_WINDOWS = ["-Dpzo.luajit.sampleUs=100", "-Dpzo.luajit.windowMs=10"]
JIT_FAILURE = re.compile(r"COMPILE SKIPPED|not compilable|out of virtual registers|out of nodes")


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--game", type=Path, required=True)
    parser.add_argument("--jdk", type=Path, required=True)
    parser.add_argument("--engine", type=Path, required=True)
    parser.add_argument("--alife", type=Path)
    parser.add_argument("--speed", action="store_true")
    parser.add_argument("--numeric-speed", action="store_true")
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    game_jar = args.game / "projectzomboid.jar"
    javac, jar_tool, java = (str(args.jdk / "bin" / t) for t in ("javac", "jar", "java"))
    engine = str(args.engine.resolve())
    failed = 0
    with TemporaryDirectory(prefix="luajitsplit-") as tmp:
        work = Path(tmp)
        classes = work / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", os.pathsep.join((str(game_jar), engine)), "-d", str(classes),
             str(KAHLUA_EARLY), *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        manifest = work / "agent.mf"
        manifest.write_text("Premain-Class: com.pzoptimizer.EarlyAgent\nCan-Retransform-Classes: true\n", encoding="ascii")
        agent = work / "agent.jar"
        run([jar_tool, "cfm", str(agent), str(manifest), "-C", str(classes), "com/pzoptimizer/EarlyAgent.class",
             "-C", str(classes), "com/pzoptimizer/EarlyAgent$1.class"], check=True)
        copy2(args.game / "stdlib.lua", work / "stdlib.lua")
        cp = os.pathsep.join((str(classes), engine, str(game_jar)))

        def check(name, jvm, mode, scan_jit):
            nonlocal failed
            print("==", name)
            cmd = [java, f"-javaagent:{agent}", "-Xss8m", "--add-opens", "java.base/java.util=ALL-UNNAMED", *SHORT_WINDOWS, *jvm]
            if scan_jit:
                cmd.append("-XX:+PrintCompilation")
            r = run([*cmd, "-cp", cp, "com.pzoptimizer.SplitCheck", *mode], cwd=work, stdout=PIPE, text=True,
                    encoding="utf-8", errors="replace")
            lines = r.stdout.splitlines()
            jit_lines = [l for l in lines if "PzoLuaFn" in l]
            for l in lines:
                if "PzoLuaFn" not in l and not re.match(r"^\s*\d+\s+\d+ ", l):
                    print("  " + l)
            if scan_jit:
                bad = [l for l in jit_lines if JIT_FAILURE.search(l)]
                print("  JIT: %d compiled-Lua compilations, %d refused" % (len(jit_lines), len(bad)))
                for l in bad[:5]:
                    print("    " + l.strip())
                if bad:
                    failed += 1
            if mode == ["numeric-speed"]:
                fixture = next((line.partition(": ")[2] for line in lines if line.startswith("Numeric fixture class: ")), "")
                c2 = [line for line in jit_lines if fixture and fixture in line
                      and re.match(r"^\s*\d+\s+\d+\s+[%!sbn ]*4\s+", line)]
                print("  C2: %d compilations for the optimized fixture" % len(c2))
            if r.returncode != 0:
                failed += 1

        check("parity, default pieces", [], ["parity"], True)
        check("parity, pieces of 6000 bytes", ["-Dpzo.luajit.piece=6000"], ["parity"], True)
        check("parity, call-only hook (Prototype loaded before PZO)", ["-Dpzo.luajit.callHook=true"], ["parity"], False)
        check("parity, pieces of 1500 bytes", ["-Dpzo.luajit.piece=1500"], ["parity"], True)
        check("parity, pieces of 200 bytes (loops cut too)", ["-Dpzo.luajit.piece=200"], ["parity"], False)
        numeric = ["-Dpzo.luaNumericTier=true", "-Dpzo.luajit.numericDiagnostics=true", "-Xverify:all"]
        check("numeric tier, deterministic promotion", numeric, ["numeric"], True)
        check("numeric tier, split regions", [*numeric, "-Dpzo.luajit.piece=1500"], ["numeric"], True)
        check("numeric tier, full parity", ["-Dpzo.luaNumericTier=true", "-Dpzo.luajit.piece=1500"], ["parity"], True)
        if args.numeric_speed:
            check("synthetic numeric tier timing", [], ["numeric-speed"], True)
        if args.alife:
            check("A-Life functions", [], ["alife", str(args.alife.resolve())], False)
        if args.speed:
            # Default sampler settings, as in game: compiles land after ~2 s of the 6 s warm-up
            check("speed", ["-Dpzo.luajit.sampleUs=1000", "-Dpzo.luajit.windowMs=1000"], ["speed"], True)
            # Nothing ever gets hot enough: "compiled" is then the hook alone on interpreted code
            check("speed, hook only (nothing compiled)", ["-Dpzo.luajit.hotMin=1000000000"], ["speed"], False)
    print("PASS" if failed == 0 else "%d checks failed" % failed)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
