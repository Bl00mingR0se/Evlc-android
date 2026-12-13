#!/usr/bin/env python3
"""
Compares rebuilt libraries with the ones of the published libvlc package, to see whether a rebuild is the same engine.

    compare-libs.py --published-aar FILE --libs DIR

  --published-aar  libvlc-all-<version>.aar as VideoLAN published it
  --libs           folder with one folder per CPU type: <abi>/libvlc.so, <abi>/libvlcjni.so (what build-in-container.sh made)

For every CPU type and each of the two libraries it prints the size, the compiler, the alignment of the segments, the
libraries that it needs, the sizes of the main sections, and the symbols that it exports (the names that only one of the two
has). It reads the libraries with readelf, which understands every CPU type. It never fails because of a difference: the
reading of the result is a person's job, and the numbers are the evidence.
"""
import argparse
import hashlib
import re
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
SECTIONS = (".text", ".rodata", ".data", ".bss", ".eh_frame", ".dynsym", ".dynstr", ".rela.dyn", ".data.rel.ro", ".init_array")


def run(*cmd):
    return subprocess.run(cmd, capture_output=True, text=True).stdout


def sections(path):
    found = {}
    for line in run("readelf", "-SW", str(path)).splitlines():
        m = re.match(r"\s*\[\s*\d+\]\s+(\S+)\s+\S+\s+[0-9a-f]+\s+[0-9a-f]+\s+([0-9a-f]+)", line)
        if m:
            found[m.group(1)] = int(m.group(2), 16)
    return found


def exported(path):
    names = set()
    for line in run("readelf", "--dyn-syms", "-W", str(path)).splitlines():
        m = re.match(r"\s*\d+:\s+[0-9a-f]+\s+\d+\s+\S+\s+(\S+)\s+\S+\s+(\S+)\s+(\S+)", line)
        if m and m.group(2) != "UND":
            names.add(m.group(3).split("@")[0])
    return names


def needed(path):
    return sorted(re.findall(r"Shared library: \[(.*?)\]", run("readelf", "-d", str(path))))


def load_alignments(path):
    return sorted(set(re.findall(r"LOAD\s+.*\s(0x[0-9a-f]+)\s*$", run("readelf", "-lW", str(path)), re.M)))


def comment(path):
    text = run("readelf", "-p", ".comment", str(path))
    return [l.split("]", 1)[1].strip()[:90] for l in text.splitlines() if "]" in l][:2]


def build_id(path):
    m = re.search(r"Build ID: ([0-9a-f]+)", run("readelf", "-n", str(path)))
    return m.group(1) if m else "none"


def version_strings(path):
    data = path.read_bytes()
    found = sorted(set(m.decode("ascii", "replace") for m in re.findall(rb"4\.0\.0-dev[-0-9a-z]*", data)))
    return found[:8], len(re.findall(rb"ssertion", data))


def compare(published_so, rebuilt_so, label):
    print("=== %s" % label)
    print("size:           published %d   rebuilt %d   (%+.2f %%)" % (
        published_so.stat().st_size, rebuilt_so.stat().st_size,
        100.0 * (rebuilt_so.stat().st_size - published_so.stat().st_size) / published_so.stat().st_size))
    print("build-id:       published %s   rebuilt %s" % (build_id(published_so), build_id(rebuilt_so)))
    for name, fn in (("compiler", comment), ("segments", load_alignments), ("needed", needed)):
        a, b = fn(published_so), fn(rebuilt_so)
        print("%-14s  %s" % (name + ":", "same: %s" % (a,) if a == b else "DIFFERENT\n    published %s\n    rebuilt   %s" % (a, b)))
    pa, pb = sections(published_so), sections(rebuilt_so)
    print("sections (bytes):  name  published  rebuilt  difference")
    for name in SECTIONS:
        if name in pa or name in pb:
            print("    %-12s %10d %10d %+10d" % (name, pa.get(name, 0), pb.get(name, 0), pb.get(name, 0) - pa.get(name, 0)))
    va, vb = version_strings(published_so), version_strings(rebuilt_so)
    print("version strings: published %s   rebuilt %s" % (va[0], vb[0]))
    print("assertion messages: published %d   rebuilt %d" % (va[1], vb[1]))
    ea, eb = exported(published_so), exported(rebuilt_so)
    print("exported symbols: published %d   rebuilt %d   in both %d" % (len(ea), len(eb), len(ea & eb)))
    only_a, only_b = sorted(ea - eb), sorted(eb - ea)
    print("  only in the published library: %d %s" % (len(only_a), only_a[:40]))
    print("  only in the rebuilt library:   %d %s" % (len(only_b), only_b[:40]))
    print()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--published-aar", required=True)
    parser.add_argument("--libs", required=True)
    args = parser.parse_args()
    archive = zipfile.ZipFile(args.published_aar)
    with tempfile.TemporaryDirectory() as scratch:
        for abi in ABIS:
            folder = Path(args.libs) / abi
            if not folder.is_dir():
                continue
            for lib in ("libvlc.so", "libvlcjni.so"):
                rebuilt = folder / lib
                if not rebuilt.is_file():
                    print("=== %s %s: not rebuilt\n" % (abi, lib))
                    continue
                target = Path(scratch) / ("%s-%s" % (abi, lib))
                target.write_bytes(archive.read("jni/%s/%s" % (abi, lib)))
                compare(target, rebuilt, "%s %s" % (abi, lib))
            cxx = folder / "libc++_shared.so"
            if cxx.is_file():
                published = archive.read("jni/%s/libc++_shared.so" % abi)
                same = hashlib.sha256(published).hexdigest() == hashlib.sha256(cxx.read_bytes()).hexdigest()
                print("=== %s libc++_shared.so: %s (published %d bytes, rebuilt %d bytes)\n" % (
                    abi, "the same file as in the package" if same else "NOT the same file as in the package",
                    len(published), cxx.stat().st_size))


if __name__ == "__main__":
    sys.exit(main())
