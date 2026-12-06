"""Compare two captured frames (Zomboid/pzo_frames/*.pzof.gz, written by FrameCapture) and report the first difference.

python tests/framecapture/framediff.py A.pzof.gz B.pzof.gz [--tol 1e-4] [--section world|ui|both] [--max 10]
python tests/framecapture/framediff.py --summary A.pzof.gz

Exit code 0 when the lists match (within --tol for floats), 1 when they differ.
To trigger a capture in game, write Zomboid/Lua/pzo_framecapture.txt containing e.g. "frames=5 label=off".
"""
from argparse import ArgumentParser
from collections import Counter
import gzip
import struct
import sys

FLOATS = ["x0", "x1", "x2", "x3", "y0", "y1", "y2", "y3", "u0", "u1", "u2", "u3", "v0", "v1", "v2", "v3", "z", "chunkDepth",
          "tex1U0", "tex1U1", "tex1U2", "tex1U3", "tex1V0", "tex1V1", "tex1V2", "tex1V3",
          "tex2U0", "tex2U1", "tex2U2", "tex2U3", "tex2V0", "tex2V1", "tex2V2", "tex2V3"]


class Reader:
    def __init__(self, data):
        self.d = data
        self.p = 0

    def take(self, fmt):
        v = struct.unpack_from(fmt, self.d, self.p)
        self.p += struct.calcsize(fmt)
        return v

    def i(self): return self.take(">i")[0]
    def b(self): return self.take(">b")[0]
    def h(self): return self.take(">h")[0]
    def f(self): return self.take(">f")[0]

    def utf(self):
        n = self.take(">H")[0]
        s = self.d[self.p:self.p + n].decode("utf-8", "replace")
        self.p += n
        return s


def load(path):
    with gzip.open(path, "rb") as fh:
        r = Reader(fh.read())
    if r.d[:4] != b"PZOF":
        raise SystemExit(f"{path}: not a frame capture")
    r.p = 4
    version = r.i()
    if version != 1:
        raise SystemExit(f"{path}: format version {version}, this tool reads 1")
    head = {"label": r.utf(), "frame": r.i(), "player": r.i(), "zoom": r.f()}
    types = [r.utf() for _ in range(r.h())]
    table = []

    def s():
        n = r.i()
        if n == -2:
            return None
        if n == -1:
            table.append(r.utf())
            return table[-1]
        return table[n]

    sections = []
    for _ in range(2):
        recs = []
        for _ in range(r.i()):
            t = r.b()
            if t == -1:
                recs.append({"type": "<empty slot>"})
                continue
            rec = {"type": types[t] if 0 <= t < len(types) else f"#{t}"}
            fl = r.b()
            rec["flipped"], rec["singleCol"] = bool(fl & 1), bool(fl & 2)
            for k in ("a", "b", "c", "d"):
                rec[k] = r.i()
            rec["f1"] = r.f()
            for k in ("col0", "col1", "col2", "col3"):
                rec[k] = r.i()
            for k in FLOATS:
                rec[k] = r.f()
            for k in ("tex1Col0", "tex1Col1", "tex1Col2", "tex1Col3"):
                rec[k] = r.i()
            rec["useAttribArray"] = r.b()
            rec["tex"], rec["tex1"], rec["tex2"] = s(), s(), s()
            n = r.h()
            rec["vars"] = None if n < 0 else tuple(r.f() for _ in range(n))
            rec["drawer"], rec["style"] = s(), s()
            recs.append(rec)
        sections.append(recs)
    return head, sections


def close(a, b, tol):
    if isinstance(a, float) and isinstance(b, float):
        if a != a and b != b:
            return True
        return abs(a - b) <= tol * max(1.0, abs(a), abs(b))
    if isinstance(a, tuple) and isinstance(b, tuple):
        return len(a) == len(b) and all(close(x, y, tol) for x, y in zip(a, b))
    return a == b


def fields_differ(ra, rb, tol):
    return [k for k in ra if k in rb and not close(ra[k], rb[k], tol)] + [k for k in ra.keys() ^ rb.keys()]


def short(rec):
    return f"{rec.get('type')} tex={rec.get('tex')} drawer={rec.get('drawer')} style={rec.get('style')}"


def compare(name, a, b, tol, limit):
    out = []
    if len(a) != len(b):
        out.append(f"{name}: {len(a)} draws vs {len(b)}")
    first = None
    differing = 0
    for i, (ra, rb) in enumerate(zip(a, b)):
        diff = fields_differ(ra, rb, tol)
        if diff:
            differing += 1
            if first is None:
                first = i
            if differing <= limit:
                out.append(f"{name}[{i}] {short(ra)}")
                for k in diff[:12]:
                    out.append(f"    {k}: {ra.get(k)!r} -> {rb.get(k)!r}")
    if differing:
        out.append(f"{name}: {differing} of {min(len(a), len(b))} aligned draws differ, first at {first}")
    if len(a) != len(b) or differing:
        ka = Counter(short(r) for r in a)
        kb = Counter(short(r) for r in b)
        gone, added = ka - kb, kb - ka
        for label, c in (("only in A", gone), ("only in B", added)):
            for k, n in c.most_common(limit):
                out.append(f"    {label}: {n} x {k}")
    return out


def summary(path):
    head, (world, ui) = load(path)
    print(f"{path}: label {head['label']}, frame {head['frame']}, player {head['player']}, zoom {head['zoom']:.3f}")
    for name, recs in (("world", world), ("ui", ui)):
        print(f"  {name}: {len(recs)} draws")
        for k, n in Counter(r["type"] for r in recs).most_common(12):
            print(f"    {n:7d} {k}")
        for k, n in Counter(r.get("drawer") for r in recs if r.get("drawer")).most_common(8):
            print(f"    {n:7d} drawer {k}")


def main():
    ap = ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("files", nargs="+")
    ap.add_argument("--tol", type=float, default=1e-4)
    ap.add_argument("--section", choices=["world", "ui", "both"], default="both")
    ap.add_argument("--max", type=int, default=10)
    ap.add_argument("--summary", action="store_true")
    args = ap.parse_args()
    if args.summary:
        for f in args.files:
            summary(f)
        return 0
    if len(args.files) != 2:
        ap.error("give two capture files")
    (ha, sa), (hb, sb) = load(args.files[0]), load(args.files[1])
    lines = []
    if ha["zoom"] != hb["zoom"] or ha["player"] != hb["player"]:
        lines.append(f"note: zoom/player differ ({ha['zoom']}/{ha['player']} vs {hb['zoom']}/{hb['player']})")
    for idx, name in ((0, "world"), (1, "ui")):
        if args.section in (name, "both"):
            lines += compare(name, sa[idx], sb[idx], args.tol, args.max)
    same = not any(not l.startswith("note:") for l in lines)
    print("\n".join(lines) if lines else "", end="\n" if lines else "")
    print("SAME" if same else "DIFFERENT")
    return 0 if same else 1


if __name__ == "__main__":
    sys.exit(main())
