"""Compares the paused parity screenshots of a benchmark run (parity=1) with Ahri on and off.

A pixel counts as still when every one of Ahri's own shots agrees on it. Only still pixels are compared with the
game's drawing, so rain, flicker and film grain don't count as differences.

python bench/ahri_parity.py <run folder> [--limit 2]
"""
import argparse
import glob
import os
import re

import numpy as np
from PIL import Image


def load(path):
    return np.asarray(Image.open(path).convert("RGB")).astype(np.int16)


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("run")
    ap.add_argument("--limit", type=int, default=2, help="largest channel difference that still counts as equal")
    args = ap.parse_args()
    groups = {}
    for path in sorted(glob.glob(os.path.join(args.run, "*_parity_*.png"))):
        m = re.match(r"(.*)_parity_(ui_)?(ahri\d+|stock\w*)\.png$", os.path.basename(path))
        if m:
            groups.setdefault((m.group(1), m.group(2) or ""), {})[m.group(3)] = path
    for (scene, ui), shots in groups.items():
        ours = [load(p) for name, p in shots.items() if name.startswith("ahri")]
        still = (np.ptp(np.stack(ours), axis=0).max(axis=2) == 0) if len(ours) > 1 else np.ones(ours[0].shape[:2], bool)
        print(f"{scene} {ui}still pixels {still.mean():.1%}")
        for name, path in shots.items():
            if name.startswith("ahri"):
                continue
            diff = np.abs(load(path) - ours[0]).max(axis=2)
            bad = still & (diff > args.limit)
            print(f"  {ui}{name}: {bad.sum()} of {still.sum()} still pixels differ by more than {args.limit}, "
                  f"largest {diff[still].max() if still.any() else 0}, any difference {(still & (diff > 0)).mean():.3%}")
            if bad.any():
                y, x = np.nonzero(bad)
                print(f"    area x {x.min()}-{x.max()}, y {y.min()}-{y.max()}")
                Image.fromarray((np.clip(diff * 8, 0, 255) * still).astype(np.uint8)).save(path.replace(".png", "_diff.png"))


if __name__ == "__main__":
    main()
