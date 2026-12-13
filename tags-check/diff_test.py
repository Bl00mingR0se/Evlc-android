#!/usr/bin/env python3
"""Compares the tag editor engine of E-VLC (Kotlin, run by TagsCli) with its reference (tags_mirror.py) on the same files.

  python3 -I diff_test.py gen <work dir>       writes <work>/scenarios.tsv and <work>/expected.tsv (and the damaged input files)
  python3 -I diff_test.py compare <work dir>   compares <work>/results.tsv (written by the Kotlin side) with the expected results

A scenario is a file and a list of edits; both sides return, after every edit, the way it was written (or the reason it was refused)
and the SHA-256 of the whole file, so the files are compared byte for byte.
"""
import base64
import hashlib
import os
import random
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import tags_mirror as t  # noqa: E402

FILES = os.path.join(HERE, "files")
FIELDS = t.FIELDS
SUPPORTED = ["tagged_v23.mp3", "tagged_v24.mp3", "notag.mp3", "plain.mp3", "tagged.flac", "nopad.flac", "prefixed.flac", "plain.flac"]
UNSUPPORTED = ["tagged.ogg", "tagged.opus", "tagged.m4a", "adts.aac", "plain.wav", "cover.png"]


def b64(s):
    return base64.b64encode(s.encode("utf-8")).decode("ascii")


def sha(b):
    return hashlib.sha256(bytes(b)).hexdigest()


def step_text(step):
    if not step:
        return "-"
    return ";".join(f + "=" + b64(v) for f, v in step.items())


def py_read(data):
    m = t.Mem(data)
    try:
        kind, fields = t.read_fields(m)
    except t.TagError as e:
        return "ERR:" + e.code
    except Exception:
        return "PYCRASH"
    s = kind
    if kind != "OTHER":
        for f in FIELDS:
            v = fields.get(f)
            s += "|" + f + "=" + ("-" if v is None else b64(v))
    return s


def py_edit(data, steps):
    m = t.Mem(data)
    parts = []
    for step in steps:
        try:
            r = t.edit_tags(m, dict(step))
        except t.TagError as e:
            r = "ERR:" + e.code
        except Exception:
            r = "PYCRASH"
        parts.append(r + "@" + sha(m.data))
    return "|".join(parts)


def py_clean(text):
    return b64(t.clean_text(text)) + "|" + ("1" if t.valid_year(text) else "0")


ALPHABET = "abcdefghijklmnopqrstuvwxyz ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 -_.,'!&()eueéüñçßåøæ日本語中文한ØΩδπ—–“”€ \t\n"


def rtext(rng):
    n = rng.choice([0, 1, 2, 5, 10, 20, 40, 80, 120, 200, 255, 256, 300])
    return "".join(rng.choice(ALPHABET) for _ in range(n))


def ryear(rng):
    return rng.choice(["", "1999", "2024", "0001", "9999", "abcd", "12", "12345", " 2001 ", "2O01"])


def rstep(rng):
    step = {}
    for f in FIELDS:
        if rng.random() < 0.45:
            step[f] = ryear(rng) if f == "year" else rtext(rng)
    return step


FIXED_STEPS = [
    {"title": "New Title", "artist": "Zoe", "year": "2020"},
    {"title": "A very long title " * 12, "album": "Ünïcödé álbum – 日本語"},
    {"genre": ""},
    {"title": "", "artist": "", "album": "", "genre": "", "year": ""},
    {"year": "abcd"},
    {"year": "12345"},
    {"year": "199"},
    {"title": "line1\nline2\ttab\x00end"},
    {},
    {"title": "T", "artist": "A", "album": "B", "genre": "G", "year": "1999"},
] + [{"title": "T" * n} for n in (1, 2, 5, 10, 50, 100, 200, 254, 255, 256, 300)]

FIXED_SEQUENCES = [
    [{"title": "short"}, {"title": "a much longer title than the one before it " * 3}, {"title": "short again"}],
    [{"title": "x" * 200, "artist": "y" * 200}, {"title": "z"}, {"artist": ""}, {"album": "w" * 255}],
    [{"year": "2001"}, {"year": ""}, {"year": "1984"}, {"genre": "Rock"}, {"genre": "Rock & Roll"}],
]


class Scenarios:
    def __init__(self, work):
        self.work = work
        self.lines = []
        self.expected = []
        self.n = 0
        os.makedirs(os.path.join(work, "in"), exist_ok=True)

    def new_id(self, kind):
        self.n += 1
        return "%s%05d" % (kind, self.n)

    def add_input(self, data, hint):
        path = os.path.join(self.work, "in", hint + ".bin")
        with open(path, "wb") as f:
            f.write(data)
        return path

    def read(self, path, data):
        i = self.new_id("r")
        self.lines.append("\t".join([i, "read", path]))
        self.expected.append((i, py_read(data)))

    def edit(self, path, data, steps):
        i = self.new_id("e")
        self.lines.append("\t".join([i, "edit", path, "|".join(step_text(s) for s in steps)]))
        self.expected.append((i, py_edit(data, steps)))

    def clean(self, text):
        i = self.new_id("c")
        self.lines.append("\t".join([i, "clean", b64(text)]))
        self.expected.append((i, py_clean(text)))

    def finish(self):
        with open(os.path.join(self.work, "scenarios.tsv"), "w", encoding="utf-8") as f:
            f.write("\n".join(self.lines) + "\n")
        with open(os.path.join(self.work, "expected.tsv"), "w", encoding="utf-8") as f:
            for i, r in self.expected:
                f.write(i + "\t" + r + "\n")


def damaged(name, data):
    """Variants of a good file: cut short, a byte changed, the tag header changed"""
    out = []
    n = len(data)
    for cut in (0, 1, 2, 3, 4, 5, 8, 9, 10, 11, 12, 15, 16, 17, 20, 30, 50, 100, 200, 500, 1000, 2000, n // 2, n - 1):
        if cut < n:
            out.append(("cut%d" % cut, data[:cut]))
    for i in range(0, 48):
        for v in (0x00, 0xFF, 0x80):
            if i < n and data[i] != v:
                b = bytearray(data)
                b[i] = v
                out.append(("b%d_%02x" % (i, v), bytes(b)))
    if data[:3] == b"ID3":
        for version in (0, 2, 3, 4, 5):
            b = bytearray(data)
            b[3] = version
            out.append(("ver%d" % version, bytes(b)))
        for flags in (0x80, 0x40, 0x20, 0x10, 0xF0, 0x01):
            b = bytearray(data)
            b[5] = flags
            out.append(("flags%02x" % flags, bytes(b)))
        for size in ((0x7F, 0x7F, 0x7F, 0x7F), (0, 0, 0, 0), (0, 0, 0, 5), (0, 0, 0x7F, 0x7F), (0x10, 0, 0, 0)):
            b = bytearray(data)
            b[6:10] = bytes(size)
            out.append(("size%02x%02x%02x%02x" % size, bytes(b)))
        # the first frame: a huge size, a lower case id
        b = bytearray(data)
        b[14:18] = b"\x7f\x7f\x7f\x7f"
        out.append(("frame_huge", bytes(b)))
        b = bytearray(data)
        b[10:14] = b"tit2"
        out.append(("frame_lower", bytes(b)))
    k = data.find(b"fLaC")
    if k >= 0:
        for j in range(4, 8):
            for v in (0x00, 0xFF, 0x80, 0x01, 0x7F, 0x04):
                if k + j < n and data[k + j] != v:
                    b = bytearray(data)
                    b[k + j] = v
                    out.append(("flac%d_%02x" % (j, v), bytes(b)))
        b = bytearray(data)
        b[k + 4] = 0x01
        out.append(("flac_not_streaminfo", bytes(b)))
    return out


def gen(work):
    s = Scenarios(work)
    names = SUPPORTED + UNSUPPORTED
    for name in names:
        path = os.path.join(FILES, name)
        data = open(path, "rb").read()
        s.read(path, data)
        for step in FIXED_STEPS:
            s.edit(path, data, [step])
        for seq in FIXED_SEQUENCES:
            s.edit(path, data, seq)
    rng = random.Random(20261213)
    for name in SUPPORTED:
        path = os.path.join(FILES, name)
        data = open(path, "rb").read()
        for k in range(40):
            steps = [rstep(rng) for _ in range(rng.randint(1, 6))]
            s.edit(path, data, steps)
    for name in SUPPORTED:
        data = open(os.path.join(FILES, name), "rb").read()
        for label, variant in damaged(name, data):
            path = s.add_input(variant, name + "_" + label)
            s.read(path, variant)
            s.edit(path, variant, [{"title": "X"}])
            s.edit(path, variant, [{"title": "A longer title that needs more room than any tag has " * 4, "year": "2001"}])
    for text in ["", " ", "  a  ", "a\tb", "a\nb", "x" * 255, "x" * 256, "x" * 300, "é" * 300, "日本語" * 100, "\x7f", "a\x00b",
                 "1999", "199", "19999", "19a9", " 1999", "1999\n", "0000", "١٢٣٤", "  \t\n  ", "a" * 254 + " b"]:
        s.clean(text)
    s.finish()
    print("scenarios written:", len(s.lines))


def compare(work):
    def load(name):
        d = {}
        with open(os.path.join(work, name), encoding="utf-8") as f:
            for line in f:
                line = line.rstrip("\n")
                if not line:
                    continue
                i, _, r = line.partition("\t")
                d[i] = r
        return d

    exp = load("expected.tsv")
    got = load("results.tsv")
    ok = mismatches = pycrash = crash = missing = 0
    bad = []
    ways = {"in place": 0, "rewritten": 0, "nothing to do": 0}
    errors = {}
    for i, e in exp.items():
        g = got.get(i)
        if g is None:
            missing += 1
            bad.append((i, "no result", e))
            continue
        if "CRASH:" in g:
            crash += 1
            bad.append((i, g, e))
            continue
        if "PYCRASH" in e:
            pycrash += 1
            continue
        if g == e:
            ok += 1
            for part in g.split("|"):
                w = part.partition("@")[0]
                if w in ways:
                    ways[w] += 1
                elif w.startswith("ERR:"):
                    errors[w] = errors.get(w, 0) + 1
        else:
            mismatches += 1
            bad.append((i, g, e))
    print("scenarios: %d  same: %d  different: %d  kotlin crashes: %d  no result: %d  reference crashed (not compared): %d" %
          (len(exp), ok, mismatches, crash, missing, pycrash))
    print("ways written in the same scenarios:", ways)
    print("refusals in the same scenarios:", dict(sorted(errors.items())))
    scenario_lines = {}
    with open(os.path.join(work, "scenarios.tsv"), encoding="utf-8") as f:
        for line in f:
            cols = line.rstrip("\n").split("\t")
            scenario_lines[cols[0]] = cols
    for i, g, e in bad[:60]:
        print("DIFF", i, scenario_lines.get(i, ["?"])[1:3])
        print("   kotlin   :", g[:300])
        print("   reference:", e[:300])
    if mismatches or crash or missing:
        print("RESULT: DIFFERENCES FOUND")
        sys.exit(1)
    print("RESULT: the engine and the reference agree on every scenario")


if __name__ == "__main__":
    if len(sys.argv) != 3 or sys.argv[1] not in ("gen", "compare"):
        print(__doc__)
        sys.exit(2)
    (gen if sys.argv[1] == "gen" else compare)(sys.argv[2])
