#!/usr/bin/env python3
"""
Puts the REBUILT libvlc of this repository into the local Maven repository that build.gradle.kts looks in first, and later
checks that the APK holds it.

What the rebuilt libvlc is: libvlc-all 4.0.0-eap29 as VideoLAN published it on Maven Central, with the native libraries
(libvlc.so, libvlcjni.so, libc++_shared.so) of the CPU types listed in the pin file built again from source, VLC patched with
the fixes of libvlc-build/patches/vlc. The workflow .github/workflows/libvlc-build.yml makes it and publishes the files as the
release "libvlc-rebuilt-<version>" of this repository. Everything about how is in README.md of this folder.

This script replaces, for the builds that use the rebuilt package, what patch-libvlc.py did to the published package (a repair
of three instructions made in the binary, because the source of the fix was not at hand).

  use-rebuilt-libvlc.py [--out DIR] [--report FILE]     downloads the package of the release, checks it against the pin file
                                                        libvlc-build/rebuilt-package.txt, and writes it to DIR (default:
                                                        build/repaired-libvlc, the folder that build.gradle.kts puts first)
  use-rebuilt-libvlc.py --check-apk APK [--out DIR]     says whether the libvlc.so of the APK are the rebuilt libraries of the
                                                        package in DIR (exit status 0 only when they all are)

The pin file holds the SHA-256 of the package, so a file of the release that is not the one that was tested is not used. The
build-id of every library is read out of the package itself: an APK whose libvlc.so has another build-id than the library of
the package was not built with it.

Exit status: 0 = done, 1 = the package could not be used (the build goes on with the original libvlc of Maven Central; the
APK check then says so), 2 = wrong call.
"""

import argparse
import hashlib
import io
import os
import re
import shutil
import struct
import sys
import time
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

GROUP_PATH = "org/videolan/android"
MODULE = "libvlc-all"
SUMS_NAME = "SHA256SUMS"
DEFAULT_REPOSITORY = "Bl00mingR0se/Evlc-android"
USER_AGENT = "e-vlc-ci (https://github.com/Bl00mingR0se/Evlc-android)"
WAIT_STEP = int(os.environ.get("LIBVLC_REBUILT_WAIT", "20"))

LINES = []


class Failure(Exception):
    pass


def say(text=""):
    print(text)
    LINES.append(text)


def annotate(level, text):
    """A GitHub Actions annotation (a line of the log that the page of the run shows on top)."""
    print("::%s title=Rebuilt libvlc::%s" % (level, text))


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def read_pin(path):
    """{key: value} of the pin file (key=value lines; lines that start with # are not read)."""
    pin = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        pin[key.strip()] = value.strip()
    for needed in ("version", "aar-sha256", "rebuilt-abis"):
        if not pin.get(needed):
            raise Failure("the pin file %s has no %s" % (path, needed))
    if not re.fullmatch(r"[0-9a-f]{64}", pin["aar-sha256"]):
        raise Failure("aar-sha256 of the pin file is not a SHA-256")
    return pin


def download(url, rounds):
    """The bytes of [url]; a few rounds with longer waits in between (a release can be a minute old)."""
    last = None
    for number in range(1, rounds + 1):
        try:
            request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(request, timeout=120) as response:
                return response.read()
        except (urllib.error.URLError, OSError) as error:
            last = error
            if isinstance(error, urllib.error.HTTPError) and error.code == 404:
                break
            if number < rounds:
                time.sleep(WAIT_STEP * number)
    raise Failure("cannot download %s (%s)" % (url, last))


def parse_sums(text):
    sums = {}
    for line in text.splitlines():
        found = re.match(r"^([0-9a-fA-F]{64}) [ *]?(\S+)\s*$", line)
        if found:
            sums[found.group(2)] = found.group(1).lower()
    return sums


def gnu_build_id(elf):
    """The GNU build-id (hex) of an ELF file, read from its note segments; None when it has none."""
    if len(elf) < 64 or elf[:4] != b"\x7fELF" or elf[5] != 1:
        raise Failure("not a little-endian ELF file")
    if elf[4] == 2:
        phoff, = struct.unpack_from("<Q", elf, 0x20)
        phentsize, phnum = struct.unpack_from("<HH", elf, 0x36)
    elif elf[4] == 1:
        phoff, = struct.unpack_from("<I", elf, 0x1C)
        phentsize, phnum = struct.unpack_from("<HH", elf, 0x2A)
    else:
        raise Failure("unknown ELF class %d" % elf[4])
    for index in range(phnum):
        base = phoff + index * phentsize
        if elf[4] == 2:
            kind, _flags, offset, _vaddr, _paddr, filesz = struct.unpack_from("<IIQQQQ", elf, base)
        else:
            kind, offset, _vaddr, _paddr, filesz = struct.unpack_from("<IIIII", elf, base)
        if kind != 4:      # PT_NOTE
            continue
        position, end = offset, offset + filesz
        while position + 12 <= end:
            namesz, descsz, note_type = struct.unpack_from("<III", elf, position)
            name_at = position + 12
            desc_at = name_at + ((namesz + 3) & ~3)
            if note_type == 3 and elf[name_at:name_at + namesz] == b"GNU\x00":
                return elf[desc_at:desc_at + descsz].hex()
            position = desc_at + ((descsz + 3) & ~3)
    return None


def package_folder(out, version):
    return Path(out) / GROUP_PATH / MODULE / version


def fetch(out, pin, repository, tag, rounds):
    """Downloads the package of the release into [out] as a local Maven repository and checks it against the pin file."""
    version = pin["version"]
    base = "https://github.com/%s/releases/download/%s" % (repository, tag)
    stem = "%s-%s" % (MODULE, version)
    say("The release %s of %s:" % (tag, repository))
    sums = parse_sums(download("%s/%s" % (base, SUMS_NAME), rounds).decode("utf-8", "replace"))
    for needed in ("%s.aar" % stem, "%s.pom" % stem):
        if needed not in sums:
            raise Failure("%s of the release does not list %s" % (SUMS_NAME, needed))
    if sums["%s.aar" % stem] != pin["aar-sha256"]:
        raise Failure("the package of the release has SHA-256 %s, the pin file expects %s (a new release has to be pinned "
                      "in libvlc-build/rebuilt-package.txt before the builds use it)" % (sums["%s.aar" % stem], pin["aar-sha256"]))
    folder = package_folder(out, version)
    shutil.rmtree(folder, ignore_errors=True)
    folder.mkdir(parents=True, exist_ok=True)
    for name in ("%s.aar" % stem, "%s.pom" % stem, "%s.module" % stem):
        if name not in sums:
            continue
        data = download("%s/%s" % (base, name), rounds)
        if sha256(data) != sums[name]:
            raise Failure("%s of the release does not match its SHA-256 in %s" % (name, SUMS_NAME))
        (folder / name).write_bytes(data)
        say("  %s: %d bytes, SHA-256 %s" % (name, len(data), sha256(data)))
    return folder


def check_package(folder, pin):
    """Raises Failure unless the package in [folder] is a sound zip whose libraries of the rebuilt CPU types are there."""
    stem = "%s-%s" % (MODULE, pin["version"])
    aar_path = folder / (stem + ".aar")
    if not (folder / (stem + ".pom")).is_file() or not aar_path.is_file():
        raise Failure("the package or its .pom is missing in %s" % folder)
    aar = aar_path.read_bytes()
    if sha256(aar) != pin["aar-sha256"]:
        raise Failure("the package in %s is not the pinned one (SHA-256 %s)" % (folder, sha256(aar)))
    with zipfile.ZipFile(io.BytesIO(aar)) as archive:
        if archive.testzip() is not None:
            raise Failure("the package is damaged")
        for abi in pin["rebuilt-abis"].split(","):
            for library in ("libvlc.so", "libvlcjni.so"):
                entry = "jni/%s/%s" % (abi, library)
                if entry not in archive.namelist():
                    raise Failure("the package has no %s" % entry)
                say("  %s: build-id %s" % (entry, gnu_build_id(archive.read(entry))))


def check_apk(apk_path, out, pin):
    """Says, for every rebuilt CPU type, whether the libvlc.so in the APK is the one of the package in [out]."""
    folder = package_folder(out, pin["version"])
    aar_path = folder / ("%s-%s.aar" % (MODULE, pin["version"]))
    say("libvlc in the APK %s:" % apk_path)
    if not aar_path.is_file():
        say("  NO REBUILT PACKAGE in %s: this build used the original libvlc of Maven Central" % folder)
        return 1
    everything = True
    with zipfile.ZipFile(aar_path) as aar, zipfile.ZipFile(apk_path) as apk:
        names = apk.namelist()
        # an APK holds the CPU types that it was built for (the universal ARM APK has no x86 libraries): only those count
        present = [abi for abi in pin["rebuilt-abis"].split(",") if any(name.startswith("lib/%s/" % abi) for name in names)]
        if not present:
            say("  the APK has no library of the CPU types that were rebuilt (%s)" % pin["rebuilt-abis"])
            everything = False
        for abi in present:
            for library in ("libvlc.so", "libvlcjni.so"):
                wanted = gnu_build_id(aar.read("jni/%s/%s" % (abi, library)))
                entry = "lib/%s/%s" % (abi, library)
                if entry not in names:
                    say("  %s: NOT IN THE APK" % entry)
                    everything = False
                    continue
                found = gnu_build_id(apk.read(entry))
                if found == wanted:
                    say("  %s: REBUILT (build-id %s)" % (entry, found))
                else:
                    say("  %s: NOT THE REBUILT LIBRARY (build-id %s, the package has %s)" % (entry, found, wanted))
                    everything = False
    if not everything:
        annotate("warning", "the APK does not hold the rebuilt libvlc: the fixes of libvlc-build/patches/vlc are not in it (see the log)")
    return 0 if everything else 1


def main():
    root = Path(__file__).resolve().parents[1]     # this script is in libvlc-build/, one level under the root of the repository
    parser = argparse.ArgumentParser(description="Use the rebuilt libvlc package of this repository.")
    parser.add_argument("--check-apk", metavar="APK", help="do not fetch anything: say whether this APK holds the rebuilt libvlc")
    parser.add_argument("--out", default=str(root / "build" / "repaired-libvlc"), help="the local Maven repository to write")
    parser.add_argument("--pin", default=str(root / "libvlc-build" / "rebuilt-package.txt"), help="the pin file")
    parser.add_argument("--report", help="also write the report to this file")
    parser.add_argument("--rounds", type=int, default=3, help="how many rounds of tries a download gets")
    parser.add_argument("--release-base", metavar="URL", help="download from here instead of the release (a test)")
    arguments = parser.parse_args()
    status = 0
    pin = None
    try:
        pin = read_pin(arguments.pin)
        if arguments.check_apk:
            status = check_apk(arguments.check_apk, arguments.out, pin)
        else:
            repository = os.environ.get("GITHUB_REPOSITORY") or DEFAULT_REPOSITORY
            tag = "libvlc-rebuilt-%s" % pin["version"]
            if arguments.release_base:
                # the address is "<base>/<file>": the same layout as the files of a release
                folder = fetch_from_base(arguments, pin)
            else:
                folder = fetch(arguments.out, pin, repository, tag, arguments.rounds)
            check_package(folder, pin)
            say("The rebuilt libvlc %s is in %s (CPU types: %s)." % (pin["version"], arguments.out, pin["rebuilt-abis"]))
    except Failure as error:
        if pin is not None and not arguments.check_apk:
            # a package that is not the pinned one must not be left where Gradle looks first
            shutil.rmtree(package_folder(arguments.out, pin["version"]), ignore_errors=True)
        say("NOT USED: %s" % error)
        annotate("warning", "the rebuilt libvlc is not used: %s. The build goes on with the original libvlc of Maven Central." % error)
        status = 1
    if arguments.report:
        Path(arguments.report).parent.mkdir(parents=True, exist_ok=True)
        Path(arguments.report).write_text("\n".join(LINES) + "\n", encoding="utf-8")
    return status


def fetch_from_base(arguments, pin):
    base = arguments.release_base.rstrip("/")
    version = pin["version"]
    stem = "%s-%s" % (MODULE, version)
    sums = parse_sums(download("%s/%s" % (base, SUMS_NAME), 1).decode("utf-8", "replace"))
    folder = package_folder(arguments.out, version)
    shutil.rmtree(folder, ignore_errors=True)
    folder.mkdir(parents=True, exist_ok=True)
    for name in ("%s.aar" % stem, "%s.pom" % stem, "%s.module" % stem):
        if name not in sums:
            continue
        data = download("%s/%s" % (base, name), 1)
        if sha256(data) != sums[name]:
            raise Failure("%s does not match its SHA-256 in %s" % (name, SUMS_NAME))
        (folder / name).write_bytes(data)
        say("  %s: %d bytes, SHA-256 %s" % (name, len(data), sha256(data)))
    return folder


if __name__ == "__main__":
    sys.exit(main())
