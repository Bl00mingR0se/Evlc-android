#!/usr/bin/env python3
# =====================================================================================================================
# patch-libvlc.py: repairs a crash bug inside libvlc 4.0.0-eap29 while E-VLC is being built
# =====================================================================================================================
#
# WHY THIS FILE IS HERE
#
#   E-VLC plays media with libvlc, the engine of VLC. It is not built here: Gradle takes the ready-made package
#   org.videolan.android:libvlc-all:4.0.0-eap29 from Maven Central. That build has a race condition in its "preparser",
#   the part of libvlc that reads tags and cover art, and makes thumbnails, on background threads. On the test phone
#   (Moto G Power 5G 2024, Android 15) it killed the app six times on 2026-12-06 between 22:44 and 22:52, always with
#   the same message, in the threads vlc-run-fetcher, vlc-run-searchl and VlcObject:
#
#       ../../include/vlc_atomic.h:73: _Bool vlc_atomic_rc_dec(vlc_atomic_rc_t *): assertion "prev" failed
#       ../../include/vlc_atomic.h:64: void vlc_atomic_rc_inc(vlc_atomic_rc_t *): assertion "prev" failed
#
#   That is a signal 6 (SIGABRT) inside libvlc's own code. No Kotlin code of E-VLC is on the stack and none can catch it,
#   so the app cannot work around it; the engine has to be repaired.
#
# THE BUG
#
#   libvlc counts the users of a request object (src/preparser/internal.c: one "request" per file that is parsed, per
#   cover that is fetched, per thumbnail) with a reference counter, vlc_atomic_rc_t. When a request is created the counter
#   is 1. The three functions that create requests (preparser_Push, preparser_GenerateThumbnail and
#   preparser_GenerateThumbnailToFiles) do this, in this order:
#
#       1. create the request, counter = 1
#       2. vlc_executor_Submit(...)       hand it to a worker thread, which starts at once
#       3. vlc_atomic_rc_inc(&req->rc)    only now take the reference that belongs to the caller
#
#   When the worker is quick (a small file, a cover that is already cached, a failed fetch), it finishes and releases its
#   reference between steps 2 and 3. The counter drops to 0, the request is freed or is about to be, and step 3 then
#   increments a counter that is already 0 (the assertion of line 64), or the release of the caller finds it at 0 (the
#   assertion of line 73). In the other order the two threads never see a counter that is too low. Those assertions are
#   live because the Maven build of libvlc is compiled with --enable-debug; without them the same race would be a
#   use-after-free, which is worse. The threads and the log lines of the six crashes match this exactly.
#
#   VideoLAN fixed it upstream (VLC commit ee4c2d8e, July 2026): take the caller's reference before the request is
#   submitted. That commit is newer than the 4.0.0-eap29 package, and no newer libvlc 4 package is published yet.
#
# WHAT THIS SCRIPT CHANGES
#
#   It takes the unchanged package, changes a few instructions of libvlc.so in it, and puts the result in a small local
#   Maven repository (build/repaired-libvlc) that build.gradle.kts puts first in the list of repositories for libvlc-all.
#   The APK therefore holds the repaired library. Nothing binary is stored in the git repository, and nothing on Maven
#   Central changes.
#
#   WHERE THE REPAIRED PACKAGE COMES FROM (three ways, in this order, when the build runs with --prefer-release):
#     1. The release "libvlc-repaired-<version>" of this GitHub repository. The package is 109 MB, more than a git
#        repository on GitHub takes in one file (100 MB), but a file of a release can be 2 GB. The workflow
#        .github/workflows/libvlc-repaired.yml, which is started by hand (the first time, and again whenever this script
#        changes), repairs the package once on GitHub's machines and publishes the files of the Maven repository (.aar,
#        .pom, .module) and their checksums (SHA256SUMS) as the files of that release. A build only downloads them from
#        there, from GitHub to GitHub, and checks them before Gradle sees them (see SAFETY). Nothing is repaired during
#        the build then.
#     2. When the release is not there, or its files do not check out: the unchanged package that Gradle keeps in its
#        download cache (every build downloads it anyway, and the workflow keeps that cache between builds), repaired here.
#     3. When that is not there either: the unchanged package downloaded from Maven Central, from its mirror at Google and
#        from the second address of Maven Central, in turn, with growing waits (Maven Central answers GitHub's build
#        machines "429 Too Many Requests" now and then), repaired here.
#   Wherever the unchanged package comes from, only one whose libvlc.so is exactly the expected one is accepted.
#
#   An instruction cannot be inserted into a compiled library, so the same order is reached in place, in each of the
#   three request creating functions:
#     (a) the request is created with a counter of 2 instead of 1 (one reference for the worker, one for the caller);
#     (b) the late "take the caller's reference" step (step 3 above) is turned into "nothing, and report that the counter
#         was not zero".
#   The counter then holds exactly the values it holds in the order that cannot race, but from the very start. The
#   changes are 6 instruction words in arm64-v8a, and 3 + 4 x 5 words in armeabi-v7a (that code has the increment as a
#   five instruction loop, and one more copy of it for requests that only fetch cover art); the tables are below, with
#   the address and the old and new value of every word. Another increment of a counter (an object of the art fetcher,
#   at 0xfdec3c in arm64-v8a and 0xbcbcbc in armeabi-v7a) is not part of this and is not touched.
#
#   The last four bytes of the library's GNU build-id are set to "EVLC". The build-id is only a label that crash reports
#   and debuggers show, so a crash report says whether it came from the repaired library or from the original one.
#
# SAFETY
#
#   * The repair is only applied to exactly the library it was written for: the SHA-256 of libvlc.so of both CPU types, the
#     build-id, the old value of every word, the call targets around the changes and the segment each address lies in
#     are all checked first. If anything differs (VideoLAN published a different file, the version changed), nothing is
#     changed, the step ends with a message, and the build goes on with the original library from Maven Central.
#   * The result is read back and checked: every other file of the package is byte for byte the same, and libvlc.so is
#     the expected one (a known SHA-256 per CPU type).
#   * A package taken from the release is not trusted for where it comes from. The SHA-256 of each file has to match the
#     list that was published with it, and the libvlc.so of both CPU types has to be exactly the repaired library whose
#     SHA-256 is written in this file (a reviewed file of the repository), with the build-id mark and the repaired
#     instructions; the .pom and the .module have to belong to the package. Anything else is thrown away and the package
#     is repaired here instead (--check-repo runs the same checks).
#   * The x86 and x86_64 libraries are left alone; the universal ARM APK of E-VLC does not contain them. (A build for an
#     x86_64 emulator, ./gradlew assembleDebug -Pandroid.injected.build.abi=x86_64, runs without this repair.)
#   * Only the race above is repaired. VideoLAN found and fixed other preparser races later (cancelling while a request is
#     submitted, thumbnails); they are not part of this file.
#
# WHEN TO REMOVE IT
#
#   When libvlcVersion in build.gradle.kts moves to a libvlc 4 package that contains VideoLAN's fix, delete this file, the
#   step "Repair libvlc" of .github/workflows/build.yml, the workflow .github/workflows/libvlc-repaired.yml, the release
#   "libvlc-repaired-<version>" and the "repairedLibvlc" repository of build.gradle.kts. Until then this script stops by
#   itself (exit status 0, a warning) when the version is not the one it was written for.
#
# LICENSE
#
#   libvlc is free software under the GNU Lesser General Public License, version 2.1 or later. This script and the
#   description above are the complete, public description of how the libvlc of an E-VLC build differs from the one that
#   VideoLAN published. The repaired package is a modified copy of VideoLAN's file, not VideoLAN's own: it is published
#   only as the files of the release "libvlc-repaired-<version>" of this repository, whose notes say what was changed and
#   that VideoLAN did not make it, and the build-id of the repaired libraries ends in "EVLC".
#
# USAGE
#
#   python3 -I .github/scripts/patch-libvlc.py [--prefer-release] [--version 4.0.0-eap29] [--out build/repaired-libvlc]
#   [--report FILE] [--rounds N] [--gradle-home DIR] [--no-cache] [--mirror URL ...] [--release-base URL]
#   For a test without network: --aar-file libvlc-all-4.0.0-eap29.aar [--pom-file ...] [--module-file ...].
#   Exit status: 0 repaired (or nothing to do), 1 nothing was changed.
#
#   python3 -I .github/scripts/patch-libvlc.py --check-repo build/repaired-libvlc
#   says whether a local Maven repository holds the repaired package, complete and consistent: what the workflow checks
#   before it publishes the files, and what the build checks before Gradle sees them. Exit status 0 only if it does.
#
#   python3 -I .github/scripts/patch-libvlc.py --check-apk EVLC-Media-Player-....apk
#   reads the libvlc.so files out of a built APK and says whether they are the repaired ones (the build runs this after
#   Gradle, so the log and the release notes say whether the APK really holds the repair). Exit status 0 only if both are.
# =====================================================================================================================

import argparse
import copy
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

# Maven Central and the places that hold the same files, in the order they are asked
MIRRORS = [
    "https://repo1.maven.org/maven2",
    "https://maven-central.storage-download.googleapis.com/maven2",
    "https://repo.maven.apache.org/maven2",
]
USER_AGENT = "e-vlc-ci (https://github.com/Bl00mingR0se/Evlc-android)"
GROUP, MODULE = "org.videolan.android", "libvlc-all"
REPAIRED_VERSION = "4.0.0-eap29"     # the only libvlc package this repair is written for
RELEASE_TAG = "libvlc-repaired-%s"   # the release of this repository that holds the repaired package (see the header)
DEFAULT_REPOSITORY = "Bl00mingR0se/Evlc-android"    # used when GITHUB_REPOSITORY is not set (outside GitHub Actions)
SUMS_NAME = "SHA256SUMS"             # the list of the files of that release with their SHA-256, published with them
WAIT_STEP = int(os.environ.get("LIBVLC_REPAIR_WAIT", "20"))     # seconds of the first wait between two rounds of tries (a test sets it low)

A64_NOP = 0xD503201F                 # nop
A32_NOP = 0xE320F000                 # nop (ARMv6K and later)
A32_MOV_R0_1 = 0xE3A00001            # mov r0, #1
BUILD_ID_MARK = b"EVLC"

PF_X = 1
PT_LOAD, PT_NOTE = 1, 4
NT_GNU_BUILD_ID = 3


class Failure(Exception):
    """Something is not as expected; nothing is changed and the build uses the original libvlc."""


# ---------------------------------------------------------------------------------------------------------------------
# The tables. Every address is a virtual address of libvlc.so, as a disassembler shows it. "old" is the 32-bit word that
# must be there, "new" the word that replaces it. All the code is in the first, executable segment of the library, where
# the virtual address and the file offset are the same; the script checks that instead of assuming it.
# ---------------------------------------------------------------------------------------------------------------------

# arm64-v8a. Each request creating function sets the counter (mov w8, #1; str x8, [x0, #0xa8]) and, after the
# vlc_executor_Submit call, takes the caller's reference with "mov w0, #1; bl <atomic add helper at 0x30b5f60>" followed
# by a test that the previous value was not 0. The "bl" becomes a nop: w0 is still 1, so the test passes.
SUBMIT_A64 = 0x1034E34               # vlc_executor_Submit
RETAIN_A64 = 0x30B5F60               # the helper that vlc_atomic_rc_inc is compiled to
MOV_W8_1, MOV_W8_2 = 0x52800028, 0x52800048
STR_RC_A64 = 0xF9005408              # str x8, [x0, #0xa8]: the counter of the request
ARM64 = {
    "elf": (64, 183),                # 64-bit, EM_AARCH64
    "sha256": "b7586ef7f9903c7f2da98385641c740c99aaf14b48541c3d12a6c53b1cd9c05c",
    "sha256_repaired": "b8a7804aacb7c5b166f1a48c4e3a54ffd808dfdaf998e7ef685239190353342d",
    "build_id": "2e6cd6b794d53c176392d824c875cec735f29118",
    "words": [
        # (address, old, new, meaning)
        (0xFDDA1C, MOV_W8_1, MOV_W8_2, "preparser_Push: the request starts with 2 references"),
        (0xFDDACC, 0x94836125, A64_NOP, "preparser_Push: no late retain after vlc_executor_Submit (also ends the cover-art-only path)"),
        (0xFDDC84, MOV_W8_1, MOV_W8_2, "preparser_GenerateThumbnail: the request starts with 2 references"),
        (0xFDDD40, 0x94836088, A64_NOP, "preparser_GenerateThumbnail: no late retain after vlc_executor_Submit"),
        (0xFDDE58, MOV_W8_1, MOV_W8_2, "preparser_GenerateThumbnailToFiles: the request starts with 2 references"),
        (0xFDDFD0, 0x94835FE4, A64_NOP, "preparser_GenerateThumbnailToFiles: no late retain after vlc_executor_Submit"),
    ],
    "same": [
        # (address, word that must be there and stays): the code around the changes
        (0xFDDA3C, STR_RC_A64), (0xFDDC8C, STR_RC_A64), (0xFDDE60, STR_RC_A64),     # the counter is stored here
        (0xFDDAC8, 0x52800020), (0xFDDD3C, 0x52800020), (0xFDDFCC, 0x52800020),     # mov w0, #1 (stays: the value that the test sees)
        (0xFDDAD0, 0xB50002C0), (0xFDDD44, 0xB40003E0), (0xFDDFD4, 0xB5000580),     # cbnz / cbz x0: the "was not 0" test
    ],
    "calls": [
        # (address, target of the bl that must be there)
        (0xFDDAC0, SUBMIT_A64), (0xFDDD34, SUBMIT_A64), (0xFDDFC4, SUBMIT_A64),
        (0xFDDACC, RETAIN_A64), (0xFDDD40, RETAIN_A64), (0xFDDFD0, RETAIN_A64),
    ],
}

# armeabi-v7a (ARM state, 4 byte instructions). The counter is set by "mov rN, #1; str rN, [rM, #0x6c]!". The late retain is
# the loop "ldrex r0, [rM]; add r1, r0, #1; strex r2, r1, [rM]; cmp r2, #0; bne <ldrex>" followed by a test of r0, the
# previous value. The loop's five words become "mov r0, #1" and four nops: r0 is nonzero, so the test passes. Three loops
# come after a vlc_executor_Submit; the fourth (0xbca810) is the one of requests that only fetch cover art.
SUBMIT_A32 = 0xC303F8
LOOP_OLD_R6 = (0xE1960F9F, 0xE2801001, 0xE1862F91, 0xE3520000, 0x1AFFFFFA)   # ldrex r0,[r6] ... bne
LOOP_OLD_R4 = (0xE1940F9F, 0xE2801001, 0xE1842F91, 0xE3520000, 0x1AFFFFFA)   # the same on r4
LOOP_NEW = (A32_MOV_R0_1, A32_NOP, A32_NOP, A32_NOP, A32_NOP)
ARM32 = {
    "elf": (32, 40),                 # 32-bit, EM_ARM
    "sha256": "9f095838467be01bc8414d1017a659101d6e86f6c05cf879c7771a709879ff36",
    "sha256_repaired": "d54f075a447e8e26a59a17a8f081700bf67c7936be35a305929bb42eb0a70f6c",
    "build_id": "1e16829967f32fb99f259c532ed5f3c126bd49f4",
    "words": [],                     # filled in below from the lists
    "same": [
        (0xBCA6F4, 0xE5A6006C), (0xBCA9F0, 0xE5A6106C), (0xBCAC34, 0xE5A4106C),     # str rN, [rM, #0x6c]!: the counter is stored here
        (0xBCA79C, 0xE3500000), (0xBCAAC0, 0xE3500000), (0xBCADEC, 0xE3500000),     # cmp r0, #0: the "was not 0" test
    ],
    "calls": [
        (0xBCA784, SUBMIT_A32), (0xBCAAA8, SUBMIT_A32), (0xBCADD4, SUBMIT_A32),
    ],
}
for _addr, _old, _new, _what in (
    (0xBCA6E4, 0xE3A00001, 0xE3A00002, "preparser_Push: the request starts with 2 references"),
    (0xBCA9E4, 0xE3A01001, 0xE3A01002, "preparser_GenerateThumbnail: the request starts with 2 references"),
    (0xBCAC30, 0xE3A01001, 0xE3A01002, "preparser_GenerateThumbnailToFiles: the request starts with 2 references"),
):
    ARM32["words"].append((_addr, _old, _new, _what))
for _addr, _old, _what in (
    (0xBCA788, LOOP_OLD_R6, "preparser_Push: no late retain after vlc_executor_Submit"),
    (0xBCA810, LOOP_OLD_R6, "preparser_Push: no late retain on the cover-art-only path"),
    (0xBCAAAC, LOOP_OLD_R6, "preparser_GenerateThumbnail: no late retain after vlc_executor_Submit"),
    (0xBCADD8, LOOP_OLD_R4, "preparser_GenerateThumbnailToFiles: no late retain after vlc_executor_Submit"),
):
    for _i in range(5):
        ARM32["words"].append((_addr + 4 * _i, _old[_i], LOOP_NEW[_i], _what + (" (word %d of 5)" % (_i + 1))))

LIBRARIES = {"arm64-v8a": ARM64, "armeabi-v7a": ARM32}     # name of the folder in the package: tables


# ---------------------------------------------------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------------------------------------------------

LINES = []


def say(text=""):
    print(text, flush=True)
    LINES.append(text)


def annotate(level, text):
    """A line that the GitHub Actions page shows as a notice or warning (the plain text is kept in the log)."""
    if os.environ.get("GITHUB_ACTIONS"):
        print("::%s::%s" % (level, text), flush=True)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def a64_bl_target(word, address):
    if word >> 26 != 0b100101:
        return None
    imm = word & 0x3FFFFFF
    if imm & 0x2000000:
        imm -= 0x4000000
    return address + (imm << 2)


def a32_bl_target(word, address):
    if word >> 24 != 0xEB:           # "always" condition, BL
        return None
    imm = word & 0xFFFFFF
    if imm & 0x800000:
        imm -= 0x1000000
    return address + 8 + (imm << 2)


def read_libvlc_version(root):
    text = (root / "build.gradle.kts").read_text(encoding="utf-8")
    found = re.search(r'"libvlcVersion"\]\s*=\s*if\s*\(vlcMajorVersionVal == 3\)\s*"[^"]*"\s*else\s*"([^"]*)"', text)
    if not found:
        raise Failure("cannot read libvlcVersion from build.gradle.kts")
    return found.group(1)


def retry_after(error):
    """The seconds that a "429 Too Many Requests" asks to wait (at most 90), 0 when it does not say."""
    try:
        return max(0, min(int(error.headers.get("Retry-After", "0")), 90))
    except (AttributeError, TypeError, ValueError):
        return 0


def download_any(urls, what, required=True, rounds=3):
    """
    The bytes of one file, asked for at each of the addresses [urls] in turn (the same file on Maven Central and on the
    places that mirror it). Maven Central answers GitHub's build machines "429 Too Many Requests" now and then: the next
    address is tried at once, and after a round in which none gave the file the wait grows (20 s, 40 s, or what the
    answer asked for) before the next round. When none of them has it after all rounds: a Failure if it is [required],
    otherwise None (a checksum or metadata file that is nice to have).
    """
    last = "no answer"
    for number in range(1, rounds + 1):
        wait = 0
        missing = 0
        for url in urls:
            try:
                request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
                with urllib.request.urlopen(request, timeout=180) as answer:
                    return answer.read()
            except urllib.error.HTTPError as error:
                last = "HTTP %d from %s" % (error.code, url)
                if error.code == 404:
                    missing += 1
                if error.code == 429:
                    wait = max(wait, retry_after(error))
            except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
                last = "%s from %s" % (error, url)
        if missing == len(urls):
            break               # every address says that the file does not exist: waiting would not change that
        if number < rounds:
            seconds = max(wait, WAIT_STEP * number)
            say("  %s: %s; trying again in %d s" % (what, last, seconds))
            time.sleep(seconds)
    if required:
        raise Failure("cannot download %s: %s" % (what, last))
    return None


def gradle_cache_files(version, home=None):
    """
    The package, the .pom and the .module of libvlc-all that Gradle keeps in its download cache, as {"aar": Path, ...} with
    the ones that exist. Every build downloads this package through Gradle, and the workflow keeps that cache between
    builds, so it is usually there. Nothing is concluded from the files: the package is checked like any other.
    """
    base = Path(home) if home else Path(os.environ.get("GRADLE_USER_HOME") or (Path.home() / ".gradle"))
    folder = base / "caches" / "modules-2" / "files-2.1" / GROUP / MODULE / version
    found = {}
    if folder.is_dir():
        for kind in ("aar", "pom", "module"):
            matches = sorted(folder.glob("*/%s-%s.%s" % (MODULE, version, kind)))
            if matches:
                found[kind] = matches[0]
    return found


def minimal_pom(version, with_marker):
    """
    A .pom for a repository that only has the package and the .module file (the Gradle cache keeps the metadata file that
    Gradle used, which is not always the .pom). Gradle reads the .module when the .pom carries the marker.
    """
    marker = "  <!-- do_not_remove: published-with-gradle-metadata -->\n" if with_marker else ""
    text = ('<?xml version="1.0" encoding="UTF-8"?>\n'
            '<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" '
            'xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">\n'
            '%s'
            '  <modelVersion>4.0.0</modelVersion>\n'
            '  <groupId>%s</groupId>\n'
            '  <artifactId>%s</artifactId>\n'
            '  <version>%s</version>\n'
            '  <packaging>aar</packaging>\n'
            '</project>\n') % (marker, GROUP, MODULE, version)
    return text.encode("utf-8")


# ---------------------------------------------------------------------------------------------------------------------
# ELF
# ---------------------------------------------------------------------------------------------------------------------

class Elf:
    def __init__(self, data, bits, machine):
        self.data = data
        if data[:4] != b"\x7fELF" or data[5] != 1:
            raise Failure("libvlc.so is not a little-endian ELF file")
        if (data[4] == 2 and bits != 64) or (data[4] == 1 and bits != 32):
            raise Failure("libvlc.so has the wrong ELF class")
        if struct.unpack_from("<H", data, 0x12)[0] != machine:
            raise Failure("libvlc.so is built for another CPU")
        self.segments = []      # (type, flags, offset, vaddr, filesz)
        if bits == 64:
            phoff = struct.unpack_from("<Q", data, 0x20)[0]
            phentsize, phnum = struct.unpack_from("<HH", data, 0x36)
            for i in range(phnum):
                p_type, p_flags, p_offset, p_vaddr, _paddr, p_filesz, _memsz, _align = struct.unpack_from(
                    "<IIQQQQQQ", data, phoff + i * phentsize)
                self.segments.append((p_type, p_flags, p_offset, p_vaddr, p_filesz))
        else:
            phoff = struct.unpack_from("<I", data, 0x1C)[0]
            phentsize, phnum = struct.unpack_from("<HH", data, 0x2A)
            for i in range(phnum):
                p_type, p_offset, p_vaddr, _paddr, p_filesz, _memsz, p_flags, _align = struct.unpack_from(
                    "<IIIIIIII", data, phoff + i * phentsize)
                self.segments.append((p_type, p_flags, p_offset, p_vaddr, p_filesz))

    def offset_of_code(self, address):
        """The file offset of a virtual address in an executable segment (4 bytes must fit)."""
        for p_type, p_flags, p_offset, p_vaddr, p_filesz in self.segments:
            if p_type == PT_LOAD and p_flags & PF_X and p_vaddr <= address and address + 4 <= p_vaddr + p_filesz:
                return p_offset + (address - p_vaddr)
        raise Failure("address 0x%x is not in an executable segment of libvlc.so" % address)

    def build_id(self):
        """(offset, bytes) of the GNU build-id."""
        for p_type, _flags, p_offset, _vaddr, p_filesz in self.segments:
            if p_type != PT_NOTE:
                continue
            pos, end = p_offset, p_offset + p_filesz
            while pos + 12 <= end:
                namesz, descsz, kind = struct.unpack_from("<III", self.data, pos)
                name_at = pos + 12
                desc_at = name_at + ((namesz + 3) & ~3)
                if kind == NT_GNU_BUILD_ID and self.data[name_at:name_at + namesz] == b"GNU\x00":
                    return desc_at, bytes(self.data[desc_at:desc_at + descsz])
                pos = desc_at + ((descsz + 3) & ~3)
        raise Failure("libvlc.so has no GNU build-id")


def word_at(elf, address):
    return struct.unpack_from("<I", elf.data, elf.offset_of_code(address))[0]


def check_known_library(abi, table, data):
    """Every check that has to pass before a byte is changed."""
    elf = Elf(data, *table["elf"])
    here = sha256(data)
    if here != table["sha256"]:
        raise Failure("%s libvlc.so is not the library this repair was written for (SHA-256 %s, expected %s)"
                      % (abi, here, table["sha256"]))
    at, build_id = elf.build_id()
    if build_id.hex() != table["build_id"]:
        raise Failure("%s libvlc.so has build-id %s, expected %s" % (abi, build_id.hex(), table["build_id"]))
    decode = a64_bl_target if table["elf"][0] == 64 else a32_bl_target
    for address, old, _new, what in table["words"]:
        if word_at(elf, address) != old:
            raise Failure("%s: 0x%x holds 0x%08x, expected 0x%08x (%s)" % (abi, address, word_at(elf, address), old, what))
    for address, word in table["same"]:
        if word_at(elf, address) != word:
            raise Failure("%s: 0x%x holds 0x%08x, expected 0x%08x (code around the change)" % (abi, address, word_at(elf, address), word))
    for address, target in table["calls"]:
        found = decode(word_at(elf, address), address)
        if found != target:
            raise Failure("%s: the call at 0x%x goes to %s, expected 0x%x" % (abi, address, hex(found) if found else "nowhere", target))
    return elf, at


def repair_library(abi, table, data):
    """The repaired bytes of a libvlc.so (a copy; the argument is not changed) and the lines for the report."""
    elf, build_id_at = check_known_library(abi, table, data)
    out = bytearray(data)
    report = []
    for address, old, new, what in table["words"]:
        offset = elf.offset_of_code(address)
        struct.pack_into("<I", out, offset, new)
        report.append("    0x%06x  file offset 0x%06x  0x%08x -> 0x%08x  %s" % (address, offset, old, new, what))
    out[build_id_at + 16:build_id_at + 20] = BUILD_ID_MARK
    new_id = bytes(out[build_id_at:build_id_at + 20]).hex()
    result = bytes(out)
    if table["sha256_repaired"] and sha256(result) != table["sha256_repaired"]:
        raise Failure("%s: the repaired libvlc.so is not the expected file (SHA-256 %s)" % (abi, sha256(result)))
    return result, new_id, report


# ---------------------------------------------------------------------------------------------------------------------
# The package
# ---------------------------------------------------------------------------------------------------------------------

def build_package(aar_bytes, aar_name):
    """The repaired package, its bytes, and report lines. Raises Failure when it is not the package we know."""
    source = zipfile.ZipFile(io.BytesIO(aar_bytes))
    names = [info.filename for info in source.infolist()]
    wanted = {"jni/%s/libvlc.so" % abi: abi for abi in LIBRARIES}
    for entry in wanted:
        if entry not in names:
            raise Failure("%s has no %s" % (aar_name, entry))
    repaired, report = {}, []
    for entry, abi in wanted.items():
        table = LIBRARIES[abi]
        data = source.read(entry)
        say("  %s: libvlc.so is %d bytes, SHA-256 %s" % (abi, len(data), sha256(data)))
        result, new_id, lines = repair_library(abi, table, data)
        repaired[entry] = result
        report.append("  %s  (build-id %s -> %s, SHA-256 of the repaired library %s)" % (abi, table["build_id"], new_id, sha256(result)))
        report.extend(lines)
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as target:
        for info in source.infolist():
            data = repaired.get(info.filename)
            if data is None:
                data = source.read(info.filename)
            copy_of = copy.copy(info)
            target.writestr(copy_of, data, compress_type=info.compress_type)
    return buffer.getvalue(), report


def verify_package(original, repaired, expected_changes):
    """Everything except the repaired libraries is the same; those have the size they had."""
    first = zipfile.ZipFile(io.BytesIO(original))
    second = zipfile.ZipFile(io.BytesIO(repaired))
    if second.testzip() is not None:
        raise Failure("the repaired package is damaged")
    if [i.filename for i in first.infolist()] != [i.filename for i in second.infolist()]:
        raise Failure("the repaired package lists other files than the original")
    changed = []
    for a, b in zip(first.infolist(), second.infolist()):
        if a.file_size != b.file_size:
            raise Failure("%s changed size" % a.filename)
        if a.CRC != b.CRC:
            changed.append(a.filename)
    if sorted(changed) != sorted(expected_changes):
        raise Failure("unexpected files differ: %s" % ", ".join(sorted(changed)))
    return changed


def rewrite_module_metadata(module_bytes, aar_name, aar_bytes):
    """Gradle's own metadata file lists the size and checksums of the package: the repaired package gets its own."""
    document = json.loads(module_bytes.decode("utf-8"))
    updated = 0
    for variant in document.get("variants", []):
        for entry in variant.get("files", []):
            if aar_name in (entry.get("url"), entry.get("name")):
                entry["size"] = len(aar_bytes)
                for algorithm in ("md5", "sha1", "sha256", "sha512"):
                    if algorithm in entry:
                        entry[algorithm] = hashlib.new(algorithm, aar_bytes, usedforsecurity=False).hexdigest()
                updated += 1
    if not updated:
        raise Failure("the .module file does not list %s" % aar_name)
    return (json.dumps(document, indent=2) + "\n").encode("utf-8"), updated


GRADLE_METADATA_MARK = re.compile(rb"[ \t]*<!--\s*do_not_remove:\s*published-with-gradle-metadata\s*-->[ \t]*\r?\n?")


def disassemble(out_dir, abi, table, data):
    """The repaired code as the NDK's llvm-objdump shows it, for the log. Best effort; never fails the repair."""
    try:
        candidates = []
        ndk = os.environ.get("ANDROID_NDK") or os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_ROOT")
        if ndk:
            candidates.append(Path(ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-objdump")
        found = shutil.which("llvm-objdump")
        if found:
            candidates.append(Path(found))
        tool = next((c for c in candidates if c.is_file()), None)
        if tool is None:
            return []
        scratch = out_dir / ("disassembly-%s.so" % abi)
        scratch.write_bytes(data)
        lines = []
        starts = sorted(a for a, _o, _n, _w in table["words"])
        # one range per group of neighbouring words
        ranges, begin, last = [], starts[0], starts[0]
        for address in starts[1:]:
            if address - last > 4:
                ranges.append((begin, last + 4))
                begin = address
            last = address
        ranges.append((begin, last + 4))
        for first, stop in ranges:
            done = subprocess.run([str(tool), "-d", "--start-address=0x%x" % (first - 8), "--stop-address=0x%x" % (stop + 4), str(scratch)],
                                  capture_output=True, text=True, timeout=120)
            shown = [l for l in done.stdout.splitlines() if re.match(r"\s+[0-9a-f]+:", l)]
            lines.append("    --- %s 0x%x - 0x%x (repaired code)" % (abi, first - 8, stop + 4))
            lines.extend("    " + l.rstrip() for l in shown)
        scratch.unlink()
        return lines
    except Exception as error:      # noqa: BLE001 - the listing is a bonus
        return ["    (no listing: %s)" % error]


def classify_library(abi, table, data):
    """
    ("repaired" | "original" | "unknown", build-id as hex) for the bytes of a libvlc.so, judged by the instructions that the
    repair changes: those are the same whether or not a build stripped the library. Raises Failure when the bytes are not a
    libvlc.so of the kind in the table.
    """
    elf = Elf(data, *table["elf"])
    _at, build_id = elf.build_id()
    repaired = all(word_at(elf, address) == new for address, _old, new, _what in table["words"])
    original = all(word_at(elf, address) == old for address, old, _new, _what in table["words"])
    if repaired and build_id.endswith(BUILD_ID_MARK):
        return "repaired", build_id.hex()
    if original:
        return "original", build_id.hex()
    return "unknown", build_id.hex()


def release_base(version):
    """The address of the files of the release that holds the repaired package (a build has GITHUB_REPOSITORY set)."""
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


def check_repo(repo, version):
    """
    Raises Failure unless the local Maven repository [repo] holds the repaired libvlc-all [version], complete and
    consistent: a package that is a sound zip file whose libvlc.so of both CPU types are exactly the repaired libraries,
    the .pom of that package and, when there is one, the .module (the size and SHA-256 that it lists are the package's).
    Returns the folder of the package.
    """
    folder = Path(repo) / GROUP.replace(".", "/") / MODULE / version
    stem = "%s-%s" % (MODULE, version)
    aar_path, pom_path, module_path = folder / (stem + ".aar"), folder / (stem + ".pom"), folder / (stem + ".module")
    for needed in (aar_path, pom_path):
        if not needed.is_file():
            raise Failure("%s is missing in %s" % (needed.name, folder))
    aar = aar_path.read_bytes()
    try:
        archive = zipfile.ZipFile(io.BytesIO(aar))
        damaged = archive.testzip()
    except zipfile.BadZipFile as error:
        raise Failure("%s is not a sound zip file (%s)" % (aar_path.name, error))
    if damaged is not None:
        raise Failure("%s is damaged (%s)" % (aar_path.name, damaged))
    names = set(archive.namelist())
    for abi, table in LIBRARIES.items():
        entry = "jni/%s/libvlc.so" % abi
        if entry not in names:
            raise Failure("%s has no %s" % (aar_path.name, entry))
        data = archive.read(entry)
        if sha256(data) != table["sha256_repaired"]:
            raise Failure("%s of %s is not the repaired library (SHA-256 %s, expected %s)"
                          % (entry, aar_path.name, sha256(data), table["sha256_repaired"]))
        state, build_id = classify_library(abi, table, data)
        if state != "repaired":
            raise Failure("%s of %s reads as %s, not as repaired" % (entry, aar_path.name, state))
        say("  %s: the repaired libvlc.so (SHA-256 %s, build-id %s)" % (abi, sha256(data), build_id))
    pom = pom_path.read_bytes()
    if b"<artifactId>%s</artifactId>" % MODULE.encode() not in pom or version.encode() not in pom:
        raise Failure("%s is not the .pom of %s:%s:%s" % (pom_path.name, GROUP, MODULE, version))
    if module_path.is_file():
        try:
            document = json.loads(module_path.read_text(encoding="utf-8"))
        except ValueError as error:
            raise Failure("%s is not valid: %s" % (module_path.name, error))
        if not isinstance(document, dict):
            raise Failure("%s is not a Gradle module metadata file" % module_path.name)
        listed = 0
        for variant in document.get("variants", []):
            for item in variant.get("files", []):
                if aar_path.name in (item.get("url"), item.get("name")):
                    if item.get("size") != len(aar) or item.get("sha256", sha256(aar)) != sha256(aar):
                        raise Failure("%s lists another size or SHA-256 than the package has" % module_path.name)
                    listed += 1
        if not listed:
            raise Failure("%s does not list %s" % (module_path.name, aar_path.name))
        say("  %s lists the package with its size and checksums (%d entries)" % (module_path.name, listed))
    elif GRADLE_METADATA_MARK.search(pom):
        raise Failure("%s asks for a .module file, and there is none" % pom_path.name)
    say("  %s and %s belong to the package" % (pom_path.name, module_path.name if module_path.is_file() else "no .module file"))
    return folder


def fetch_release(scratch, version, base, rounds):
    """
    Downloads the files of the release of the repaired package from [base] into [scratch], as a local Maven repository.
    The list SHA256SUMS comes first; every file that it names is downloaded and compared with its SHA-256. Raises Failure
    when the release is not there or a file is wrong.
    """
    stem = "%s-%s" % (MODULE, version)
    text = download_any(["%s/%s" % (base, SUMS_NAME)], "%s of the release" % SUMS_NAME, rounds=rounds)
    sums = parse_sums(text.decode("utf-8", "replace"))
    wanted = [name for name in ("%s.aar" % stem, "%s.pom" % stem, "%s.module" % stem) if name in sums]
    for needed in ("%s.aar" % stem, "%s.pom" % stem):
        if needed not in wanted:
            raise Failure("%s does not list %s" % (SUMS_NAME, needed))
    folder = scratch / GROUP.replace(".", "/") / MODULE / version
    folder.mkdir(parents=True)
    for name in wanted:
        data = download_any(["%s/%s" % (base, name)], "%s of the release" % name, rounds=rounds)
        if sha256(data) != sums[name]:
            raise Failure("%s of the release does not match its SHA-256 in %s" % (name, SUMS_NAME))
        (folder / name).write_bytes(data)
        say("  %s: %d bytes, SHA-256 matches %s" % (name, len(data), SUMS_NAME))


def check_apk(apk_path):
    """Reads the libvlc.so of a built APK and says whether the instructions that the repair changes are the repaired ones.

    This is the proof that Gradle really used the repaired package (and not the original one from Maven Central): the
    code of the library is the same whether or not the build stripped its symbols. Exit status 0 only when every
    library in the table is repaired."""
    say("libvlc in the APK %s:" % apk_path)
    everything = True
    with zipfile.ZipFile(apk_path) as archive:
        names = set(archive.namelist())
        # EVLC: split APKs. An APK holds the libraries of one CPU type (or of both, the universal one): only those count.
        present = [abi for abi in LIBRARIES if any(name.startswith("lib/%s/" % abi) for name in names)]
        if not present:
            say("  the APK has no libvlc of the CPU types in the table (%s)" % ", ".join(LIBRARIES))
            everything = False
        for abi, table in LIBRARIES.items():
            if abi not in present:
                continue
            entry = "lib/%s/libvlc.so" % abi
            if entry not in names:
                say("  %s: NOT IN THE APK" % abi)
                everything = False
                continue
            try:
                state, build_id = classify_library(abi, table, archive.read(entry))
            except Failure as error:
                say("  %s: UNKNOWN (%s)" % (abi, error))
                everything = False
                continue
            if state == "repaired":
                say("  %s: REPAIRED (build-id %s)" % (abi, build_id))
            elif state == "original":
                say("  %s: NOT REPAIRED, the original libvlc of Maven Central (build-id %s)" % (abi, build_id))
                everything = False
            else:
                say("  %s: UNKNOWN, neither the original nor the repaired instructions (build-id %s)" % (abi, build_id))
                everything = False
    if not everything:
        annotate("warning", "the APK does not hold the repaired libvlc: the race can crash the app (see the log)")
    return 0 if everything else 1


def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Repair the reference count race of libvlc 4.0.0-eap29 in a local Maven repository.")
    parser.add_argument("--check-apk", metavar="APK", help="do not repair anything: say whether this APK holds the repaired libvlc")
    parser.add_argument("--check-repo", metavar="DIR",
                        help="do not repair anything: say whether this local Maven repository holds the repaired libvlc, complete and consistent")
    parser.add_argument("--prefer-release", action="store_true",
                        help="first try the finished package of the release libvlc-repaired-<version> of this repository (GITHUB_REPOSITORY)")
    parser.add_argument("--release-base", metavar="URL",
                        help="where the files of that release are (for tests; default: their download address on GitHub)")
    parser.add_argument("--rounds", type=int, default=3,
                        help="how many rounds of tries a download gets; the wait between two rounds grows (default 3)")
    parser.add_argument("--version", help="libvlc version (default: libvlcVersion of build.gradle.kts)")
    parser.add_argument("--out", default=str(root / "build" / "repaired-libvlc"), help="the local Maven repository to write")
    parser.add_argument("--report", help="also write the report to this file")
    parser.add_argument("--aar-file", help="use this package instead of the one in the Gradle cache or a download")
    parser.add_argument("--pom-file", help="use this .pom instead of the one in the Gradle cache or a download")
    parser.add_argument("--module-file", help="use this .module instead of the one in the Gradle cache or a download")
    parser.add_argument("--gradle-home", help="the Gradle user home with the download cache (default: GRADLE_USER_HOME, or ~/.gradle)")
    parser.add_argument("--no-cache", action="store_true", help="do not look in the Gradle download cache")
    parser.add_argument("--mirror", action="append", metavar="URL",
                        help="download from this Maven repository (repeat for more) instead of Maven Central and its mirrors")
    parser.add_argument("--no-listing", action="store_true", help="do not list the repaired code with llvm-objdump")
    args = parser.parse_args()

    if args.check_apk:
        return check_apk(args.check_apk)

    if args.check_repo:
        code = 1
        try:
            version = args.version or read_libvlc_version(root)
            say("libvlc repair: checking the repository %s for libvlc-all %s" % (args.check_repo, version))
            check_repo(args.check_repo, version)
            say("OK: the repository holds the repaired libvlc-all %s" % version)
            code = 0
        except Failure as error:
            say("NOT OK: %s" % error)
        except Exception as error:      # noqa: BLE001 - a mistake in this script is reported, not thrown
            say("NOT OK: unexpected %s: %s" % (type(error).__name__, error))
        if args.report:
            try:
                Path(args.report).parent.mkdir(parents=True, exist_ok=True)
                Path(args.report).write_text("\n".join(LINES) + "\n", encoding="utf-8")
            except OSError as error:
                print("cannot write the report: %s" % error)
        return code

    out = Path(args.out).resolve()
    scratch = out.with_name(out.name + ".tmp")

    def write_report():
        try:
            if args.report:
                Path(args.report).parent.mkdir(parents=True, exist_ok=True)
                Path(args.report).write_text("\n".join(LINES) + "\n", encoding="utf-8")
        except OSError as error:
            print("cannot write the report: %s" % error)

    try:
        version = args.version or read_libvlc_version(root)
        say("libvlc repair (reference count race of the preparser), libvlc-all %s" % version)
        if version != REPAIRED_VERSION:
            say("Nothing to do: this repair was written for libvlc-all %s only. Check whether the libvlc of %s still needs it "
                "(see the header of this file); if VideoLAN's fix is in, remove the step." % (REPAIRED_VERSION, version))
            annotate("warning", "libvlc repair skipped: it was written for %s, the build uses %s" % (REPAIRED_VERSION, version))
            shutil.rmtree(out, ignore_errors=True)
            write_report()
            return 0

        for folder in (out, scratch):
            shutil.rmtree(folder, ignore_errors=True)
        out.parent.mkdir(parents=True, exist_ok=True)

        if args.prefer_release and not args.aar_file:
            base = (args.release_base or release_base(version)).rstrip("/")
            say("the finished package of the release: %s" % base)
            try:
                fetch_release(scratch, version, base, args.rounds)
                check_repo(scratch, version)
                scratch.rename(out)
                say("")
                say("repaired libvlc-all %s taken from the release, written to %s" % (version, out))
                annotate("notice", "libvlc %s: the repaired package of the release is used (checked)" % version)
                write_report()
                return 0
            except Failure as error:
                say("  the release cannot be used: %s" % error)
                say("  the package is repaired here instead")
                shutil.rmtree(scratch, ignore_errors=True)
            say("")

        mirrors = [m.rstrip("/") for m in args.mirror] if args.mirror else MIRRORS
        base_urls = ["%s/%s/%s/%s/%s-%s" % (m, GROUP.replace(".", "/"), MODULE, version, MODULE, version) for m in mirrors]
        aar_name = "%s-%s.aar" % (MODULE, version)
        cached = {} if (args.aar_file or args.no_cache) else gradle_cache_files(version, args.gradle_home)

        if args.aar_file:
            aar = Path(args.aar_file).read_bytes()
            say("package: %s (%d bytes)" % (args.aar_file, len(aar)))
        elif "aar" in cached:
            aar = cached["aar"].read_bytes()
            say("package: %s, from the download cache of Gradle (%d bytes)" % (cached["aar"], len(aar)))
        else:
            say("package: not in the download cache of Gradle, downloading %s.aar" % base_urls[0])
            aar = download_any([base + ".aar" for base in base_urls], aar_name, rounds=args.rounds)
            say("  %d bytes" % len(aar))
            checksum = download_any([base + ".aar.sha1" for base in base_urls], aar_name + ".sha1", required=False, rounds=1)
            found = re.match(rb"\s*([0-9a-fA-F]{40})", checksum or b"")
            if found:
                if hashlib.sha1(aar, usedforsecurity=False).hexdigest() != found.group(1).decode().lower():
                    raise Failure("the downloaded package does not match its SHA-1 on Maven Central")
                say("  SHA-1 matches the one on Maven Central")
            else:
                say("  (no SHA-1 file to compare with)")

        # The two small metadata files. With the package at hand they are not waited for: Gradle needs only one of them.
        have_package = bool(args.aar_file or "aar" in cached)
        small_rounds = 1 if have_package else args.rounds
        if args.pom_file:
            pom = Path(args.pom_file).read_bytes()
        elif "pom" in cached:
            pom = cached["pom"].read_bytes()
        elif args.aar_file:
            pom = None
        else:
            pom = download_any([base + ".pom" for base in base_urls], "the .pom file", required=False, rounds=small_rounds)
        if args.module_file:
            module = Path(args.module_file).read_bytes()
        elif "module" in cached:
            module = cached["module"].read_bytes()
        elif args.pom_file or args.aar_file:
            module = None
        else:
            module = download_any([base + ".module" for base in base_urls], "the .module file", required=False, rounds=small_rounds)
        if pom is None and module is None:
            raise Failure("neither the .pom nor the .module of %s:%s:%s could be found" % (GROUP, MODULE, version))
        if pom is None:
            say("  no .pom file: a minimal one is written next to the .module file, which is what Gradle reads")
            pom = minimal_pom(version, with_marker=True)
        elif b"<artifactId>%s</artifactId>" % MODULE.encode() not in pom or version.encode() not in pom:
            raise Failure("the .pom is not the one of %s:%s:%s" % (GROUP, MODULE, version))

        say("")
        say("checks and changes:")
        repaired, report = build_package(aar, aar_name)
        verify_package(aar, repaired, ["jni/%s/libvlc.so" % abi for abi in LIBRARIES])
        say("  the repaired package is complete: only the libvlc.so of %s differ" % ", ".join(LIBRARIES))
        for line in report:
            say(line)
        if not args.no_listing:
            archive = zipfile.ZipFile(io.BytesIO(repaired))
            for abi, table in LIBRARIES.items():
                for line in disassemble(out.parent, abi, table, archive.read("jni/%s/libvlc.so" % abi)):
                    say(line)

        # The local Maven repository: <out>/org/videolan/android/libvlc-all/<version>/
        folder = scratch / GROUP.replace(".", "/") / MODULE / version
        folder.mkdir(parents=True)
        (folder / aar_name).write_bytes(repaired)
        module_new = None
        if module is not None:
            try:
                module_new, count = rewrite_module_metadata(module, aar_name, repaired)
                say("  .module: size and checksums of the package updated (%d entries)" % count)
            except (Failure, ValueError) as error:       # not the file we know: Gradle reads the .pom alone
                say("  .module: %s; the .pom is used alone" % error)
        else:
            say("  no .module file: the .pom is used alone")
        if module_new is not None:
            (folder / ("%s-%s.module" % (MODULE, version))).write_bytes(module_new)
        else:
            pom = GRADLE_METADATA_MARK.sub(b"", pom)     # the mark tells Gradle to look for the .module file that is not there
        (folder / ("%s-%s.pom" % (MODULE, version))).write_bytes(pom)
        scratch.rename(out)
        say("")
        say("repaired libvlc-all %s written to %s" % (version, out))
        annotate("notice", "libvlc %s repaired (arm64-v8a and armeabi-v7a): see the step log" % version)
        write_report()
        return 0
    except Failure as error:
        shutil.rmtree(scratch, ignore_errors=True)
        shutil.rmtree(out, ignore_errors=True)
        say("")
        say("NOT REPAIRED, nothing was changed: %s" % error)
        say("The build goes on with the unchanged libvlc from Maven Central (the race can crash the app again).")
        annotate("warning", "libvlc was NOT repaired: %s" % error)
        write_report()
        return 1
    except Exception as error:      # noqa: BLE001 - a mistake in this script must never break the build
        shutil.rmtree(scratch, ignore_errors=True)
        shutil.rmtree(out, ignore_errors=True)
        say("")
        say("NOT REPAIRED, nothing was changed: unexpected %s: %s" % (type(error).__name__, error))
        say("The build goes on with the unchanged libvlc from Maven Central (the race can crash the app again).")
        annotate("warning", "libvlc was NOT repaired: unexpected %s: %s" % (type(error).__name__, error))
        write_report()
        return 1


if __name__ == "__main__":
    sys.exit(main())
