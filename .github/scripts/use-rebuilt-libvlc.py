#!/usr/bin/env python3
# =====================================================================================================================
# use-rebuilt-libvlc.py: puts E-VLC's own rebuilt libvlc package where Gradle reads it first
# =====================================================================================================================
#
# WHY THIS FILE IS HERE
#
#   E-VLC plays media with libvlc 4.0.0-eap29. VideoLAN's published package of it (Maven Central) has bugs that are fixed
#   in the sources of VLC but not in a published package (the preparser race that aborts the app, and a series of fixes of
#   the audio output, the clock and the decoder). The repository Evlc-libvlc (public) rebuilds the package from the sources of
#   VLC and libvlcjni with those fixes (its workflow libvlc-build.yml; the patches are listed in its PATCHES.md). The result is
#   published as the files of the release "libvlc-rebuilt-4.0.0-eap29" of THAT repository (since 2026-12-19; before that the
#   release of this repository, built by libvlc-recon.yml and libvlc-build.yml here, was used, and it is still there): the
#   package is 109 MB, more than a git repository takes in one file, but a file of a release can be 2 GB.
#
#   Compared with the published package, only the native libraries (libvlc.so and libvlcjni.so of the four CPU types) and
#   res/values/values.xml differ. The Java classes and libc++_shared.so are the same files (the report compare-patched.txt of
#   the release lists every section of every library).
#
# WHAT THIS SCRIPT DOES
#
#   It downloads the .aar and the .pom of that release, and the list SHA256SUMS, from GitHub (a build downloads from GitHub
#   to GitHub), and writes them to build/repaired-libvlc, the local Maven repository that build.gradle.kts puts first for
#   libvlc-all, so the APK is built with the rebuilt library. Nothing binary is stored in the git repository.
#
#   SAFETY. The SHA-256 of both files are written in this script (PINNED below): a release whose files were replaced, or a
#   download that was cut or changed, is refused, and so is a list SHA256SUMS that does not say the same. To use another
#   rebuild, the new SHA-256 are written here in a commit, which is how a change of the engine is seen in the history.
#   The package must also be a sound zip file that holds the Java classes and a libvlc.so with a build-id for each CPU type of
#   the APK. The .pom of the release carries the line that tells Gradle to look for a .module file, and the release has none:
#   that line is taken out of the copy that is written (the SHA-256 is checked before).
#
#   NOT FATAL. When anything is wrong the script says why, writes nothing, and exits with 1; the workflow then goes on with
#   .github/scripts/patch-libvlc.py, which repairs the published package as before.
#
#   THE PROOF. "--check-apk APK" reads the build-id of libvlc.so out of the APK itself, for each CPU type, and compares it
#   with the one of the rebuilt package (a build-id is kept when Android's tools strip a library, so it tells which build of
#   the library is in the APK). Exit status 0: the APK holds the rebuilt libvlc.
#
# USAGE
#
#   python3 -I .github/scripts/use-rebuilt-libvlc.py [--report FILE]        download, check, write build/repaired-libvlc
#   python3 -I .github/scripts/use-rebuilt-libvlc.py --check-apk APK        say whether the APK holds the rebuilt libvlc
#   --out DIR            the local Maven repository (default build/repaired-libvlc of the repository)
#   --release-base URL   where the files are (default: the release of the repository Evlc-libvlc; a file:// folder works for a test)
#
# Exit status: 0 done, 1 not done (nothing was written / the APK does not hold it).
# =====================================================================================================================

import argparse
import hashlib
import os
import re
import shutil
import struct
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

GROUP = "org.videolan.android"
MODULE = "libvlc-all"
VERSION = "4.0.0-eap29"
STEM = "%s-%s" % (MODULE, VERSION)
RELEASE_TAG = "libvlc-rebuilt-%s" % VERSION
# The repository that builds and publishes the package: public, so a build downloads from it without a token
DEFAULT_REPOSITORY = "Bl00mingR0se/Evlc-libvlc"
SUMS_NAME = "SHA256SUMS"

# The files of the release, with their SHA-256 (the ones that its list SHA256SUMS gives, made by libvlc-build.yml)
PINNED = {
    STEM + ".aar": "b9fea27993228c6817d1141d921e2011f8f113c361f7136a636ec350cf2c47fe",
    STEM + ".pom": "8fd693c01182de34911ece2626fd3420364b9d5ea2b4fdaa7551219c45a2047f",
}

# The CPU types of the APK (the package has two more, which the APK does not hold)
ABIS = ("arm64-v8a", "armeabi-v7a")

# The line of a .pom that tells Gradle to read a .module file instead (the release has no such file)
GRADLE_METADATA_MARK = re.compile(rb"[ \t]*<!--\s*do_not_remove:\s*published-with-gradle-metadata\s*-->[ \t]*\r?\n?")

ROOT = Path(__file__).resolve().parents[2]
LINES = []


class Failure(Exception):
    pass


def say(text=""):
    print(text, flush=True)
    LINES.append(text)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def release_base():
    # NOT the repository of the running workflow (GITHUB_REPOSITORY is Evlc-android here): the package is made elsewhere
    return "https://github.com/%s/releases/download/%s" % (DEFAULT_REPOSITORY, RELEASE_TAG)


def download(url, what, rounds=3):
    """The bytes at [url]; a few tries with growing waits (GitHub answers 429 and 5xx now and then), none for 403 and 404."""
    last = None
    for attempt in range(1, rounds + 1):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": "evlc-build"})
            with urllib.request.urlopen(request, timeout=180) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            last = error
            if error.code in (403, 404):
                break
        except (urllib.error.URLError, OSError) as error:
            last = error
        say("  %s: try %d of %d failed (%s)" % (what, attempt, rounds, last))
        if attempt < rounds:
            time.sleep(5 * attempt)
    raise Failure("%s could not be downloaded from %s (%s)" % (what, url, last))


def parse_sums(text):
    """{file name: SHA-256} from the lines of a SHA256SUMS file, "<64 hex digits>  <name>" as sha256sum writes them."""
    sums = {}
    for line in text.splitlines():
        found = re.match(r"^([0-9a-fA-F]{64}) [ *]?(\S+)\s*$", line)
        if found:
            sums[found.group(2)] = found.group(1).lower()
    return sums


def build_id(data):
    """The GNU build-id of a little-endian ELF file as hex, None when it has none."""
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[5] != 1:
        return None
    is64 = data[4] == 2
    try:
        if is64:
            phoff, = struct.unpack_from("<Q", data, 0x20)
            phentsize, phnum = struct.unpack_from("<HH", data, 0x36)
        else:
            phoff, = struct.unpack_from("<I", data, 0x1C)
            phentsize, phnum = struct.unpack_from("<HH", data, 0x2A)
        for index in range(phnum):
            base = phoff + index * phentsize
            p_type, = struct.unpack_from("<I", data, base)
            if p_type != 4:  # PT_NOTE
                continue
            if is64:
                offset, size = struct.unpack_from("<QQ", data, base + 8)[0], struct.unpack_from("<Q", data, base + 32)[0]
            else:
                offset, size = struct.unpack_from("<I", data, base + 4)[0], struct.unpack_from("<I", data, base + 16)[0]
            position, end = offset, min(offset + size, len(data))
            while position + 12 <= end:
                name_size, desc_size, note_type = struct.unpack_from("<III", data, position)
                name_at = position + 12
                desc_at = name_at + ((name_size + 3) & ~3)
                if note_type == 3 and data[name_at:name_at + name_size] == b"GNU\x00":
                    return data[desc_at:desc_at + desc_size].hex()
                position = desc_at + ((desc_size + 3) & ~3)
    except struct.error:
        return None
    return None


def package_build_ids(aar_path):
    """{CPU type: build-id of its libvlc.so} of a package; Failure when it is not a sound package of the rebuilt kind."""
    try:
        archive = zipfile.ZipFile(str(aar_path))
        damaged = archive.testzip()
    except zipfile.BadZipFile as error:
        raise Failure("%s is not a sound zip file (%s)" % (Path(aar_path).name, error))
    if damaged is not None:
        raise Failure("%s is damaged (%s)" % (Path(aar_path).name, damaged))
    names = set(archive.namelist())
    for needed in ("classes.jar", "AndroidManifest.xml"):
        if needed not in names:
            raise Failure("%s has no %s" % (Path(aar_path).name, needed))
    ids = {}
    for abi in ABIS:
        entry = "jni/%s/libvlc.so" % abi
        if entry not in names:
            raise Failure("%s has no %s" % (Path(aar_path).name, entry))
        found = build_id(archive.read(entry))
        if not found:
            raise Failure("%s of %s has no build-id" % (entry, Path(aar_path).name))
        ids[abi] = found
    return ids


def install(out, base):
    """Downloads, checks and writes the package to the local Maven repository [out]. Raises Failure, writes nothing then."""
    say("rebuilt libvlc %s from %s" % (VERSION, base))
    sums = parse_sums(download("%s/%s" % (base, SUMS_NAME), SUMS_NAME).decode("utf-8", "replace"))
    scratch = Path(tempfile.mkdtemp(prefix="rebuilt-libvlc-"))
    try:
        folder = scratch / GROUP.replace(".", "/") / MODULE / VERSION
        folder.mkdir(parents=True)
        for name, pinned in PINNED.items():
            if sums.get(name) != pinned:
                raise Failure("%s of the release does not list %s with the SHA-256 that is written in this script (%s)"
                              % (SUMS_NAME, name, pinned))
            data = download("%s/%s" % (base, name), name)
            if sha256(data) != pinned:
                raise Failure("%s of the release is not the file that is written in this script (SHA-256 %s, expected %s)"
                              % (name, sha256(data), pinned))
            if name.endswith(".pom"):
                if b"<artifactId>%s</artifactId>" % MODULE.encode() not in data or VERSION.encode() not in data:
                    raise Failure("%s is not the .pom of %s:%s:%s" % (name, GROUP, MODULE, VERSION))
                data = GRADLE_METADATA_MARK.sub(b"", data)
            (folder / name).write_bytes(data)
            say("  %s: %d bytes, SHA-256 %s as written in this script" % (name, len(data), pinned))
        for abi, found in package_build_ids(folder / (STEM + ".aar")).items():
            say("  %s: libvlc.so with build-id %s" % (abi, found))
        target = Path(out) / GROUP.replace(".", "/") / MODULE / VERSION
        if target.exists():
            shutil.rmtree(str(target))
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(folder), str(target))
        say("written to %s: the APK is built with the rebuilt libvlc" % target)
    finally:
        shutil.rmtree(str(scratch), ignore_errors=True)


def check_apk(apk_path, out):
    """0 when the APK holds, for each CPU type, the libvlc.so of the rebuilt package that [out] holds, else 1."""
    aar = Path(out) / GROUP.replace(".", "/") / MODULE / VERSION / (STEM + ".aar")
    if not aar.is_file():
        say("rebuilt libvlc: the package is not in %s, this build did not use it" % out)
        return 1
    expected = package_build_ids(aar)
    archive = zipfile.ZipFile(apk_path)
    names = set(archive.namelist())
    good = True
    # EVLC: split APKs. An APK holds the libraries of one CPU type (or of both, the universal one): only those count.
    present = [abi for abi in ABIS if any(name.startswith("lib/%s/" % abi) for name in names)]
    if not present:
        say("  the APK has no library of the CPU types that were rebuilt (%s)" % ", ".join(ABIS))
        good = False
    for abi in present:
        entry = "lib/%s/libvlc.so" % abi
        if entry not in names:
            say("  %s: not in the APK" % entry)
            good = False
            continue
        found = build_id(archive.read(entry))
        if found == expected[abi]:
            say("  %s: the rebuilt libvlc (build-id %s)" % (entry, found))
        else:
            say("  %s: NOT the rebuilt libvlc (build-id %s in the APK, %s in the rebuilt package)" % (entry, found, expected[abi]))
            good = False
    return 0 if good else 1


def main():
    parser = argparse.ArgumentParser(description="Puts the rebuilt libvlc package where Gradle reads it first.")
    parser.add_argument("--check-apk", metavar="APK", help="do not download anything: say whether this APK holds the rebuilt libvlc")
    parser.add_argument("--out", default=str(ROOT / "build" / "repaired-libvlc"), help="the local Maven repository")
    parser.add_argument("--release-base", metavar="URL", help="the address of the files (default: the release of the repository Evlc-libvlc)")
    parser.add_argument("--report", help="also write the report to this file")
    args = parser.parse_args()
    status = 1
    try:
        if args.check_apk:
            say("the APK holds the rebuilt libvlc?")
            status = check_apk(args.check_apk, args.out)
        else:
            install(args.out, args.release_base or release_base())
            status = 0
    except Failure as error:
        say("rebuilt libvlc NOT used: %s" % error)
        if not args.check_apk:
            print("::warning title=Rebuilt libvlc::not used (%s); the published package is repaired instead" % error, flush=True)
    except (OSError, zipfile.BadZipFile) as error:
        say("rebuilt libvlc: %s" % error)
    finally:
        if args.report:
            with open(args.report, "a", encoding="utf-8") as handle:
                handle.write("\n".join(LINES) + "\n")
    return status


if __name__ == "__main__":
    sys.exit(main())
