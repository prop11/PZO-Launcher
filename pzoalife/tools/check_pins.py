"""Which PZOAmodOptim pins an A-Life install still matches.

Run it after every A-Life update:
    python check_pins.py <A-Life version folder, e.g. ...\\3803984183\\mods\\ProjectALifeNPCs\\42.20>
    python check_pins.py <new folder> --old <folder of the release the pins were made for>

A changed file only switches its feature off in game (the original Lua runs), so nothing breaks, but the speed-up is
gone until the pin is moved. With --old it prints the diff of each changed file. If the diff doesn't touch the code a
feature copies (listed below), move the pin to the printed hash and rerun build.py --alife, which runs the parity
check against the new files.
"""
from argparse import ArgumentParser
from difflib import unified_diff
from hashlib import sha256
from pathlib import Path
import re
import sys

PINS = Path(__file__).resolve().parent.parent / "src/com/pzoptimizer/alife/SourcePins.java"

USES = {
    "alifeperception.lua": "Perception.nearbyActors shortlist loop, zombieSnapshot, cellOrder/buildCells",
    "alifecombatapproach.lua": "Combat.openingWithin",
    "alifehandlers.lua": "Handlers.add/put/runnerOne (slot.simple, list, count, entry fn/raw/safe/name)",
    "alifeaifence.lua": "Fence.zombieEntry, local onZombieUpdate up to the rejected return, perfbOn, handsRecheck",
    "alifehorderelations.lua": "Horde.fastEntry, guard, zombieEntry, fastOn, betweenBeats, onZombieUpdate up to "
                               "the beat check, local nextThinkAt",
    "alifedrivingseats.lua": "S.guardCollision idle return",
    "alifeoutpostspeed.lua": "Speed.onSquare waitCount return",
    "alifesquareload.lua": "SquareLoad.onSquare queue path, runGated, bodies, drain",
    "alifeanimationclient.lua": "applyPresentation, humanSkinTexture and the presentation signature",
    "alifeexperiments.lua": "Experiments.animBlocked and Experiments.enabled (only these two are hashed)",
    "alifeanimtest.lua": "T.allows, T.installGate, T.scope, data.global",
    "alifeinvestigation.lua": "onWorldSound echo loop, the clean-up loop of Investigation.note",
    "alifeaimwatch.lua": "Aim.scan before sampling aim, and the fight guard in Aim.apply",
    "aliferelations.lua": "Relations.hostileToPlayer",
    "alifetargetpolicy.lua": "TargetPolicy.canAttack player and actor checks",
    "alifemodulestances.lua": "holdoutStep damage escalation and the holdout warning handler",
    "alifeedgestuck.lua": "Stuck.zombiesNear radius and floor filters",
    "alifemodulehorderetreat.lua": "Horde.count radius and floor filters",
    "alifenpcfootsteps.lua": "Foot.byUid, human step ownership and the human footstep cue",
}


def pins():
    text = PINS.read_text(encoding="utf-8")
    files = re.findall(r'"(media/lua/[^"]+\.lua)"', text)
    hashes = re.findall(r'"([0-9a-f]{64})"', text)
    if len(files) != len(hashes) or not files:
        sys.exit(f"could not read the pins from {PINS}")
    return list(zip(files, hashes))


def find(root, pinned):
    for path in root.rglob("*.lua"):
        if path.relative_to(root).as_posix().lower().endswith(pinned):
            return path
    return None


def text(path):
    source = path.read_bytes().decode("utf-8").replace("\r\n", "\n")
    if path.name.lower() == "alifeexperiments.lua":
        # Same part as SourcePins.part
        start = source.find("function Experiments.animBlocked(name)")
        end = source.find("function Experiments.list()", max(start, 0))
        return "" if start < 0 or end < 0 else source[start:end]
    return source


def main():
    parser = ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("alife", type=Path)
    parser.add_argument("--old", type=Path, help="A-Life folder the current pins were made from, for diffs")
    args = parser.parse_args()
    changed = 0
    for pinned, digest in pins():
        path = find(args.alife, pinned)
        name = pinned.rsplit("/", 1)[1]
        if path is None:
            print(f"MISSING  {pinned}  (feature off: {USES.get(name, '?')})")
            changed += 1
            continue
        now = sha256(text(path).encode("utf-8")).hexdigest()
        if now == digest:
            print(f"ok       {pinned}")
            continue
        changed += 1
        print(f"CHANGED  {pinned}\n         new hash {now}\n         code used: {USES.get(name, '?')}")
        old = find(args.old, pinned) if args.old else None
        if old is not None:
            sys.stdout.writelines(unified_diff(text(old).splitlines(True), text(path).splitlines(True),
                                               f"old/{name}", f"new/{name}", n=2))
    print(f"\n{changed} of {len(pins())} pins need a look" if changed else "\nall pins match")
    return 1 if changed else 0


if __name__ == "__main__":
    sys.exit(main())
