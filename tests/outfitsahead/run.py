"""Offline check: ZombieOutfitsAhead's IsoWorld.sceneCullZombies patch applies after the other cull patches and verifies, and its outfit tables resolve.

python tests/outfitsahead/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin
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
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    engine = str(args.engine.resolve())
    jar = str(args.game / "projectzomboid.jar")
    others = [str(p) for p in sorted(args.game.glob("*.jar")) if p.name not in ("projectzomboid.jar", "PZOptimEngine.jar")]
    with TemporaryDirectory(prefix="outfitsahead-") as tmp:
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
        r = run([java, "-Xverify:all", "-cp", os.pathsep.join([str(classes), engine, jar, *others]), "com.pzoptimizer.OutfitsAheadTest",
                 jar, engine, *others])
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())
