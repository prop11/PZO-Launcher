"""Offline check: InstancedModelShader turns the stock and the fully patched basicEffect (pzoe_shadercheck output,
every PZOE card on) into instanced pairs that compile and link with glslang.

python tests/instancedmodel/run.py --jdk "C:/Program Files/Java/jdk-26.0.2.1" [--shaders <pzoe_shadercheck_out>]
Run Modding/tools/pzoe_shadercheck.py first so the patched files exist.
"""
from argparse import ArgumentParser
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory, gettempdir
import os
import re
import sys

GLSLANG = os.environ.get("PZOE_GLSLANG", r"C:\VulkanSDK\1.4.341.1\Bin\glslangValidator.exe")
UTIL = Path(os.environ.get("PZOE_SHADER_DIR", r"K:\SteamLibrary\steamapps\common\ProjectZomboid\media\shaders")) / "util"
# the game links each #include's .glsl body as its own unit of the same stage
FRAG_UNITS = ("math", "hueShift")


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--jdk", type=Path, required=True)
    ap.add_argument("--shaders", type=Path, default=Path(gettempdir()) / "pzoe_shadercheck_out")
    args = ap.parse_args()
    here = Path(__file__).resolve().parent
    src = here.parents[1] / "src" / "com" / "pzoptimizer" / "InstancedModelShader.java"
    javac, java = (str(args.jdk / "bin" / t) for t in ("javac", "java"))
    bad = 0
    with TemporaryDirectory(prefix="instmodel-") as tmp:
        classes = Path(tmp) / "classes"
        run([javac, "--release", "17", "-nowarn", "-d", str(classes), str(src),
             *map(str, (here / "src").rglob("*.java"))], check=True)
        for kind in ("orig", "patched"):
            vert = args.shaders / f"basiceffect.vert.{kind}.vert"
            frag = args.shaders / f"basiceffect.frag.{kind}.frag"
            out = Path(tmp) / kind
            r = run([java, "-cp", str(classes), "com.pzoptimizer.InstancedModelTest", str(vert), str(frag), str(out)])
            if r.returncode != 0:
                print(f"FAIL {kind}: generator refused")
                bad += 1
                continue
            units = []
            for name in FRAG_UNITS:
                u = out / f"{name}.frag"
                text = (UTIL / f"{name}.glsl").read_text()
                text = re.sub(r'#include "(\w+)"', lambda m: (UTIL / f"{m.group(1)}.h").read_text(), text)
                u.write_text(text)
                units.append(str(u))
            g = run([GLSLANG, "-l", str(out / "inst.vert"), str(out / "inst.frag"), *units], capture_output=True, text=True)
            if g.returncode != 0:
                print(f"FAIL {kind}: glslang\n{g.stdout}{g.stderr}")
                keep = Path(gettempdir()) / f"instmodel_{kind}"
                keep.mkdir(exist_ok=True)
                for f in out.iterdir():
                    (keep / f.name).write_text(f.read_text())
                print(f"  kept in {keep}")
                bad += 1
            else:
                print(f"ok {kind}: compiles and links ({(out / 'members.txt').read_text().count(chr(10))} members)")
    print("problems:", bad)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
