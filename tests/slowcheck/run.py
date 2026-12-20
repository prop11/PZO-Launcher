"""Offline check of the slowdown check: launch steps across launches, the Ahri-off launch, the report and caller-only workers.

python tests/slowcheck/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1"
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
    args = parser.parse_args()
    here = Path(__file__).resolve().parent
    root = here.parents[1]
    cp = os.pathsep.join(map(str, (args.game / "projectzomboid.jar", root / "third_party" / "asm" / "pzo-asm-shaded.jar")))
    java = args.jdk / "bin" / "java"
    with TemporaryDirectory(prefix="pzo-slowcheck-") as tmp:
        sources = Path(tmp) / "sources.txt"
        files = sorted((root / "src").rglob("*.java")) + sorted(here.glob("*.java"))
        sources.write_text("\n".join(f'"{p.as_posix()}"' for p in files), encoding="utf-8")
        run([str(args.jdk / "bin" / "javac"), "--release", "17", "-nowarn", "-cp", cp, "-d", tmp, f"@{sources}"], check=True)
        home = Path(tmp) / "home"
        (home / "Zomboid" / "Lua").mkdir(parents=True)
        full_cp = os.pathsep.join((tmp, cp))
        failed = []

        def go(*mode):
            r = run([str(java), f"-Duser.home={home}", "-cp", full_cp, "com.pzoptimizer.SlowCheckTest", *mode],
                    capture_output=True, text=True, cwd=tmp, timeout=120)
            if r.returncode != 0:
                failed.append(" ".join(mode))
            print(r.stdout.strip())
            return r.stdout

        def expect(out, part, what):
            if part not in out:
                failed.append(what + ": expected " + part)

        # A stock step gets two tries, then the check is dropped so the game can't stay stock
        go("write", "stock")
        expect(go("launch"), "STEP=stock ticking=true stock=true", "first stock launch")
        expect(go("launch"), "STEP=stock ticking=true", "second stock launch")
        expect(go("launch"), "STEP= ticking=false stock=false", "third launch drops the check")
        if (home / "Zomboid" / "Lua" / "pzo_slowcheck.txt").exists():
            failed.append("state file still there after the check was dropped")

        expect(go("ahri"), "AHRI=true", "Ahri on by default")
        go("write", "noahri")
        expect(go("ahri"), "AHRI=false GAME=false", "noahri launch turns both Ahri halves off")
        go("write", "report")
        expect(go("launch"), "STEP=report ticking=false", "report launch measures nothing")
        expect(go("ahri"), "AHRI=true", "report launch has Ahri back")

        go("report")
        go("workers")
        if failed:
            raise SystemExit("FAILED: " + "; ".join(failed))
        print("slowcheck OK")


if __name__ == "__main__":
    main()
