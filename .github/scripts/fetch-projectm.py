#!/usr/bin/env python3
# -*- coding: utf-8 -*-
r"""
fetch-projectm.py: puts libevlc_projectm.so, the engine of the visualizer's Milkdrop preset import, into the app build.

WHAT THE LIBRARY IS
  libprojectM (https://github.com/projectM-visualizer/projectm, LGPL 2.1 or later) is the engine that reads and draws
  Milkdrop style presets (".milk" files). libevlc_projectm.so is that engine, linked together with the small JNI bridge of
  E-VLC (native/projectm/evlc_projectm.cpp), one file per CPU type. See native/projectm/README.md.

WHY THIS SCRIPT AND NOT A C++ BUILD HERE
  Compiling libprojectM takes a while and needs the NDK, CMake and the projectM sources with their submodules, and a build
  of the APK has no business doing that every time. The manual workflow .github/workflows/projectm-android.yml compiles it
  once and publishes the two files as the release "projectm-android-<version>" of this repository, together with a list of
  their SHA-256 (SHA256SUMS). This script, a step of build.yml, takes the files from that release and puts them in
  application/vlc-android/jniLibs/<cpu>/, the folder that the Gradle build of the module vlc-android packages native
  libraries from. The folder is not part of the repository (.gitignore); it only exists during a build.

WHAT IT CHECKS before it keeps a file
  - the file is named in SHA256SUMS of the release and its SHA-256 is the listed one;
  - it is an ELF shared library of the CPU type of its folder (a 64 bit AArch64 file for arm64-v8a, a 32 bit ARM one for
    armeabi-v7a);
  - for arm64-v8a every LOAD segment is aligned to 16 KB (the memory page size of newer phones; the library is linked that
    way, so a file that is not is not the one that the workflow made);
  - it holds the JNI function that the Kotlin side calls first.
  All CPU types are taken or none: a half filled folder would give an APK whose preset import works on one phone and not on
  another.

WHEN THE RELEASE IS NOT THERE (it was not made yet, or a download fails)
  The script says so (a warning, and the report) and ends with success: the app builds without the library and the
  visualizer then has its built-in effects only (the Kotlin side loads the library when the screen opens and does without
  it when it is not there). --require makes that an error instead.

HOW TO RUN IT
  python3 -I .github/scripts/fetch-projectm.py [--version 4.1.8] [--out DIR] [--report FILE] [--require] [--base URL]
  --base is the folder that the files are taken from (any address urllib reads, also file:///some/folder); the default is
  the release of this repository (GITHUB_REPOSITORY of a build).
"""

import argparse
import hashlib
import os
import re
import shutil
import struct
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

DEFAULT_VERSION = "4.1.8"             # the libprojectM version of the release; the workflow's default tag is v<this>
RELEASE_TAG = "projectm-android-%s"   # the release of this repository that holds the libraries
DEFAULT_REPOSITORY = "Bl00mingR0se/Evlc-android"   # used when GITHUB_REPOSITORY is not set (outside GitHub Actions)
SUMS_NAME = "SHA256SUMS"
LIBRARY = "libevlc_projectm"          # libevlc_projectm-<cpu>.so in the release, libevlc_projectm.so in jniLibs/<cpu>/
USER_AGENT = "e-vlc-ci (https://github.com/Bl00mingR0se/Evlc-android)"
JNI_MARK = b"Java_org_videolan_vlc_gui_visualizer_projectm_ProjectMNative_nativeCreate"
MIN_SIZE, MAX_SIZE = 100 * 1024, 64 * 1024 * 1024
WAIT_STEP = int(os.environ.get("PROJECTM_FETCH_WAIT", "10"))     # seconds before the second try (a test sets it low)

# the CPU types that the APK holds (packagedAbis of application/app/build.gradle.kts) with what the ELF file must say
ABIS = {
    "arm64-v8a":   {"bits": 64, "machine": 183, "must_align_16k": True},      # EM_AARCH64
    "armeabi-v7a": {"bits": 32, "machine": 40, "must_align_16k": False},      # EM_ARM
}

LINES = []


class Failure(Exception):
    """Something that keeps the libraries out of the build (the text says what)."""


def say(text=""):
    print(text, flush=True)
    LINES.append(text)


def annotate(level, text):
    """A line that the GitHub Actions page shows as a notice or warning (the plain text is kept in the log)."""
    if os.environ.get("GITHUB_ACTIONS"):
        print("::%s::%s" % (level, text), flush=True)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def default_base(version):
    repository = os.environ.get("GITHUB_REPOSITORY") or DEFAULT_REPOSITORY
    return "https://github.com/%s/releases/download/%s" % (repository, RELEASE_TAG % version)


def parse_sums(text):
    """{file name: SHA-256} from the lines of a SHA256SUMS file, "<64 hex digits>  <name>" as sha256sum writes them."""
    sums = {}
    for line in text.splitlines():
        found = re.match(r"^([0-9a-fA-F]{64}) [ *]?(\S+)\s*$", line)
        if found:
            sums[found.group(2)] = found.group(1).lower()
    return sums


def download(url, what, tries=3):
    """The bytes at [url]. A missing file (404) is final at once; anything else is tried again after a wait."""
    last = "no answer"
    for number in range(1, tries + 1):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=180) as answer:
                return answer.read()
        except urllib.error.HTTPError as error:
            last = "HTTP %d" % error.code
            if error.code == 404:
                raise Failure("%s is not there (HTTP 404, %s)" % (what, url))
        except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as error:
            last = str(error)
        if number < tries:
            say("  %s: %s; trying again in %d s" % (what, last, WAIT_STEP * number))
            time.sleep(WAIT_STEP * number)
    raise Failure("cannot download %s: %s" % (what, last))


def load_segments(data):
    """
    [(type, align)] of the program headers of an ELF file, with (bits, machine, file type) of its header.
    Raises Failure when the bytes are not a little endian ELF file.
    """
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise Failure("not an ELF file")
    bits = {1: 32, 2: 64}.get(data[4])
    if bits is None or data[5] != 1:
        raise Failure("not a little endian 32 or 64 bit ELF file")
    file_type, machine = struct.unpack_from("<HH", data, 16)
    if bits == 64:
        phoff, = struct.unpack_from("<Q", data, 32)
        phentsize, phnum = struct.unpack_from("<HH", data, 54)
    else:
        phoff, = struct.unpack_from("<I", data, 28)
        phentsize, phnum = struct.unpack_from("<HH", data, 42)
    if phentsize < (56 if bits == 64 else 32) or phnum == 0 or phoff + phentsize * phnum > len(data):
        raise Failure("the program headers of the ELF file are not where they should be")
    segments = []
    for index in range(phnum):
        base = phoff + index * phentsize
        kind, = struct.unpack_from("<I", data, base)
        align, = struct.unpack_from("<Q", data, base + 48) if bits == 64 else struct.unpack_from("<I", data, base + 28)
        segments.append((kind, align))
    return segments, bits, machine, file_type


def check_library(abi, data):
    """
    Raises Failure unless [data] is a shared library for [abi] that is fit to be packaged. Returns a short description,
    and says in it when the segments are not aligned for 16 KB pages in a library where that is not required.
    """
    rule = ABIS[abi]
    if not MIN_SIZE <= len(data) <= MAX_SIZE:
        raise Failure("its size (%d bytes) is not that of a library" % len(data))
    segments, bits, machine, file_type = load_segments(data)
    if file_type != 3:                                   # ET_DYN
        raise Failure("it is not a shared library (ELF type %d)" % file_type)
    if bits != rule["bits"] or machine != rule["machine"]:
        raise Failure("it holds code for another CPU type (%d bit, machine %d)" % (bits, machine))
    loads = [align for kind, align in segments if kind == 1]     # PT_LOAD
    if not loads:
        raise Failure("it has no LOAD segment")
    aligned = all(align >= 0x4000 for align in loads)
    if rule["must_align_16k"] and not aligned:
        raise Failure("its LOAD segments are not aligned to 16 KB (%s)" % ", ".join(hex(align) for align in loads))
    if JNI_MARK not in data:
        raise Failure("it does not hold the JNI function nativeCreate of the bridge")
    return "%d bit, LOAD alignment %s%s" % (bits, "/".join(sorted(set(hex(a) for a in loads))),
                                             "" if aligned else " (NOT 16 KB: fine for 32 bit phones, which use 4 KB pages)")


def fetch(out, base):
    """Downloads, checks and writes the libraries. Raises Failure when one is not right; [out] is empty in that case."""
    say("Taking %s from %s" % (LIBRARY, base))
    sums = parse_sums(download("%s/%s" % (base, SUMS_NAME), "%s of the release" % SUMS_NAME).decode("utf-8", "replace"))
    found = {}
    for abi in ABIS:
        name = "%s-%s.so" % (LIBRARY, abi)
        if name not in sums:
            raise Failure("%s does not list %s" % (SUMS_NAME, name))
        data = download("%s/%s" % (base, name), name)
        if sha256(data) != sums[name]:
            raise Failure("%s does not match its SHA-256 in %s" % (name, SUMS_NAME))
        try:
            what = check_library(abi, data)
        except Failure as error:
            raise Failure("%s: %s" % (name, error))
        say("  %-12s %9d bytes, SHA-256 %s, %s" % (abi, len(data), sha256(data), what))
        found[abi] = data
    shutil.rmtree(out, ignore_errors=True)
    for abi, data in found.items():
        folder = out / abi
        folder.mkdir(parents=True)
        (folder / (LIBRARY + ".so")).write_bytes(data)
    say("Written to %s: %s" % (out, ", ".join(sorted(found))))


def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Takes libevlc_projectm.so of each CPU type from the release of this repository.")
    parser.add_argument("--version", default=DEFAULT_VERSION, help="the libprojectM version of the release (default %(default)s)")
    parser.add_argument("--out", default=str(root / "application" / "vlc-android" / "jniLibs"), help="the folder that gets <cpu>/%s.so" % LIBRARY)
    parser.add_argument("--base", help="the folder (address) that the files are taken from, instead of the release")
    parser.add_argument("--report", help="also write what is said to this file")
    parser.add_argument("--require", action="store_true", help="end with an error when the libraries can not be taken")
    args = parser.parse_args()

    out = Path(args.out)
    shutil.rmtree(out, ignore_errors=True)               # nothing of an earlier run stays: all of it or none of it
    status = 0
    try:
        fetch(out, args.base or default_base(args.version))
    except Failure as error:
        shutil.rmtree(out, ignore_errors=True)
        say("NOT TAKEN: %s" % error)
        say("The app is built without the Milkdrop preset import (the visualizer keeps its built-in effects). "
            "Run the workflow \"libprojectM for Android (manual)\" to make the release, then build again.")
        annotate("warning", "libprojectM was not taken: %s" % error)
        status = 1 if args.require else 0
    if args.report:
        Path(args.report).parent.mkdir(parents=True, exist_ok=True)
        Path(args.report).write_text("\n".join(LINES) + "\n", encoding="utf-8")
    return status


if __name__ == "__main__":
    sys.exit(main())
