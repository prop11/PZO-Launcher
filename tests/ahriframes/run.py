"""Offline check of Ahri's interpolation on world images captured by a benchmark run (fgcapture=N).

Hidden OpenGL window, the game is never started. Every inner frame is made from its two neighbours and compared with
the real one, next to just holding the frame before and to averaging both.

python tests/ahriframes/run.py --out <folder> <frames folder> [<frames folder> ...]
python tests/ahriframes/run.py            pacing, made up scenes and the path to the screen, needs no capture
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys
import zipfile


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, default=Path("K:/SteamLibrary/steamapps/common/ProjectZomboid"))
    ap.add_argument("--jdk", type=Path, default=Path("C:/Program Files/Java/jdk-26.0.2.1"))
    ap.add_argument("--out", type=Path)
    ap.add_argument("--step", type=int, default=1, help="frames to each neighbour")
    ap.add_argument("--dump", type=Path, help="folder for the made up scenes as pictures")
    ap.add_argument("--variants", help="interpolator settings to try, like \"RATIO 0.6,SINGLE 1;NO_MOVERS\"")
    ap.add_argument("--ahead-only", action="store_true", help="skip the in-between images, much quicker")
    ap.add_argument("--sprint", action="store_true", help="only the made up sprint, with --variants and --dump")
    ap.add_argument("--pacing-only", action="store_true", help="only the simulated frame times, no OpenGL")
    ap.add_argument("--trace", action="store_true", help="show where OpenGL errors come from")
    ap.add_argument("frames", type=Path, nargs="*")
    args = ap.parse_args()
    if args.frames and not args.out:
        ap.error("--out is needed with captured frames")
    repo = Path(__file__).resolve().parents[2]
    game_jar = args.game / "projectzomboid.jar"
    with TemporaryDirectory(prefix="ahriframes-") as tmp:
        tmp = Path(tmp)
        classes = tmp / "classes"
        classes.mkdir()
        with zipfile.ZipFile(repo / "third_party" / "asm" / "pzo-asm-shaded.jar") as asm:
            asm.extractall(classes)
        sources = sorted((repo / "src").rglob("*.java")) + sorted((Path(__file__).parent / "src").rglob("*.java"))
        listing = tmp / "sources.txt"
        listing.write_text("".join(f'"{p.as_posix()}"\n' for p in sources), encoding="utf-8")
        r = run([str(args.jdk / "bin" / "javac"), "--release", "21", "-nowarn", "-XDsuppressNotes", "-cp",
                 os.pathsep.join(map(str, [game_jar, classes])), "-d", str(classes), "@" + str(listing)],
                capture_output=True, text=True)
        if r.returncode:
            sys.exit(r.stdout + r.stderr)
        probe = ["com.pzoptimizer.InterpolateProbe", str(args.out.resolve()), *(str(f.resolve()) for f in args.frames)] \
            if args.frames else ["com.pzoptimizer.SprintProbe" if args.sprint else "com.pzoptimizer.FrameGenCheck"]
        return run([str(args.game / "jre64" / "bin" / "java.exe"), "--enable-native-access=ALL-UNNAMED", "-Xmx2g", f"-Dstep={args.step}", "-Dpzo.ahriFrameGeneration=true",
                    *([f"-Ddump={args.dump.resolve()}"] if args.dump else []),
                    *([f"-Dvariants={args.variants}"] if args.variants else []), *(["-DaheadOnly=true"] if args.ahead_only else []), *(["-Dtrace=1"] if args.trace else []), *(["-DpacingOnly=true"] if args.pacing_only else []),
                    "-Duser.home=" + str(tmp / "home"), "-cp", os.pathsep.join(map(str, [classes, game_jar])),
                    *probe],
                   cwd=args.game).returncode


if __name__ == "__main__":
    sys.exit(main())
