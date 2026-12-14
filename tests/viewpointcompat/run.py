"""Offline check: which PZO patches stand down, and which stay, when the 3D camera mod loads from the main menu list.

python tests/viewpointcompat/run.py --game "K:/SteamLibrary/steamapps/common/ProjectZomboid" --jdk "C:/Program Files/Java/jdk-26.0.2.1" --engine bin --mod "K:/SteamLibrary/steamapps/workshop/content/108600/3809306528/mods/Viewpoint/42/media/java/client/Viewpoint.jar"
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sys

# Every launch option on, so each optional patch is tried too
OPTIONS = ["zombieModelBatch", "residentPuddles", "halfResolutionFog", "onePassFog", "atlasSpriteBatch",
           "playerSightBatch", "retainedPanelDraw", "bloodTextureAppend", "animalLosIndex", "chunkCoverageMask",
           "farChunkTargets", "fixedSimulation", "drawPlan", "charDrawPrep", "textureFilterCache",
           "shareAnimationKeyframes", "indexedEntityBuckets", "texturePackCache", "depthMapCache", "zombieGroupTick",
           "parallelChunkRecalc", "zoomEase", "fmodAsync", "animSetsAtBoot", "itemParamSwitch", "skipLogos",
           "noLoadFade", "noIntroWait", "offscreenZombieTier", "zombieImpostors", "spriteQuadWriter"]


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--game", type=Path, required=True)
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--engine", type=Path, required=True)
    ap.add_argument("--mod", type=Path, required=True)
    ap.add_argument("--asm", type=Path, default=Path(__file__).resolve().parents[2] / "third_party" / "asm" / "pzo-asm-shaded.jar",
                    help="shaded ASM, needed when --engine is a fresh javac output rather than bin")
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    game_jar = args.game / "projectzomboid.jar"
    cp = os.pathsep.join([str(args.engine.resolve()), str(args.asm), str(game_jar)])
    with TemporaryDirectory(prefix="viewpointcompat-") as tmp:
        classes = Path(tmp) / "classes"
        run([javac, "--release", "17", "-nowarn", "-cp", cp, "-d", str(classes),
             *map(str, sorted((here / "src").rglob("*.java")))], check=True)
        props = [f"-Dpzo.{o}=true" for o in OPTIONS]
        r = run([java, f"-Duser.home={tmp}", *props, "-cp", os.pathsep.join([str(classes), cp]),
                 "com.pzoptimizer.ViewpointCompatCheck", str(game_jar), str(args.mod)], cwd=str(args.game))
    return r.returncode


if __name__ == "__main__":
    sys.exit(main())
