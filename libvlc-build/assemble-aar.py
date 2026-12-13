#!/usr/bin/env python3
"""
Makes the files of a Maven repository for the rebuilt libvlc: the package as VideoLAN published it, with the libraries of the
CPU types that were rebuilt put in the place of the published ones.

    assemble-aar.py --version 4.0.0-eap29 --published DIR --libs DIR --out DIR [--vlc-revision REV] [--expect-sha256 HEX]

  --published  folder with libvlc-all-<version>.aar, .pom and .module exactly as they are on Maven Central
  --libs       folder with one folder per CPU type that was rebuilt: <abi>/libvlc.so, <abi>/libvlcjni.so, <abi>/libc++_shared.so
  --out        folder that gets org/videolan/android/libvlc-all/<version>/ with the .aar, .pom and .module, and SHA256SUMS
  --vlc-revision  the short VLC revision of the rebuild; it replaces build_vlc_revision in res/values/values.xml of the package
  --expect-sha256 the SHA-256 that the published package must have (stops a package that is not the one this was made for)

Everything of the published package that is not one of those libraries stays as it is, byte for byte (the Java classes, the
resources, the scripts, the other CPU types): the Java side is the one libvlcjni made for that package, and the rebuild
does not touch it. The .module file (Gradle's own description of the package) gets the size and the checksums of the new
package; the .pom stays as it is.
"""
import argparse
import copy
import hashlib
import io
import json
import re
import sys
import zipfile
from pathlib import Path

GROUP_PATH = "org/videolan/android/libvlc-all"
LIBRARIES = ("libvlc.so", "libvlcjni.so", "libc++_shared.so")
KNOWN_ABIS = ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")


class Failure(Exception):
    pass


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--version", required=True)
    parser.add_argument("--published", required=True)
    parser.add_argument("--libs", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--vlc-revision")
    parser.add_argument("--expect-sha256")
    args = parser.parse_args()

    stem = "libvlc-all-%s" % args.version
    published = Path(args.published)
    aar_bytes = (published / (stem + ".aar")).read_bytes()
    pom_bytes = (published / (stem + ".pom")).read_bytes()
    module_path = published / (stem + ".module")
    module_bytes = module_path.read_bytes() if module_path.is_file() else None
    print("published package: %d bytes, SHA-256 %s" % (len(aar_bytes), sha256(aar_bytes)))
    if args.expect_sha256 and sha256(aar_bytes) != args.expect_sha256.lower():
        raise Failure("the published package is not the one this was made for (expected SHA-256 %s)" % args.expect_sha256)

    source = zipfile.ZipFile(io.BytesIO(aar_bytes))
    names = [info.filename for info in source.infolist()]

    replacements = {}
    libs_root = Path(args.libs)
    for abi in KNOWN_ABIS:
        folder = libs_root / abi
        if not folder.is_dir():
            continue
        for lib in LIBRARIES:
            path = folder / lib
            entry = "jni/%s/%s" % (abi, lib)
            if not path.is_file():
                raise Failure("%s has no %s" % (folder, lib))
            if entry not in names:
                raise Failure("the published package has no %s" % entry)
            replacements[entry] = path.read_bytes()
    if not replacements:
        raise Failure("no rebuilt library found in %s" % libs_root)
    print("rebuilt CPU types: %s" % ", ".join(sorted({e.split("/")[1] for e in replacements})))

    values_entry = "res/values/values.xml"
    if args.vlc_revision:
        values = source.read(values_entry).decode("utf-8")
        new_values, count = re.subn(r'(<string name="build_vlc_revision"[^>]*>)[^<]*(</string>)',
                                    lambda m: m.group(1) + args.vlc_revision + m.group(2), values)
        if count != 1:
            raise Failure("%s does not hold build_vlc_revision exactly once" % values_entry)
        replacements[values_entry] = new_values.encode("utf-8")
        print("build_vlc_revision: %s" % args.vlc_revision)

    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as target:
        for info in source.infolist():
            data = replacements.get(info.filename)
            if data is None:
                data = source.read(info.filename)
            clone = copy.copy(info)
            target.writestr(clone, data, compress_type=info.compress_type)
    new_aar = buffer.getvalue()

    # the check: same files in the same order, and only the replaced ones differ
    after = zipfile.ZipFile(io.BytesIO(new_aar))
    if after.testzip() is not None:
        raise Failure("the new package is damaged")
    if [i.filename for i in after.infolist()] != names:
        raise Failure("the new package lists other files than the published one")
    changed = []
    for a, b in zip(source.infolist(), after.infolist()):
        if source.read(a.filename) != after.read(b.filename):
            changed.append(a.filename)
    if set(changed) - set(replacements):
        raise Failure("unexpected difference: %s" % ", ".join(sorted(set(changed) - set(replacements))))
    for name, data in replacements.items():
        if after.read(name) != data:
            raise Failure("%s is not what was meant to go in" % name)

    folder = Path(args.out) / GROUP_PATH / args.version
    folder.mkdir(parents=True, exist_ok=True)
    (folder / (stem + ".aar")).write_bytes(new_aar)
    (folder / (stem + ".pom")).write_bytes(pom_bytes)
    if module_bytes is not None:
        document = json.loads(module_bytes.decode("utf-8"))
        updated = 0
        for variant in document.get("variants", []):
            for entry in variant.get("files", []):
                if (stem + ".aar") in (entry.get("url"), entry.get("name")):
                    entry["size"] = len(new_aar)
                    for algorithm in ("md5", "sha1", "sha256", "sha512"):
                        if algorithm in entry:
                            entry[algorithm] = hashlib.new(algorithm, new_aar, usedforsecurity=False).hexdigest()
                    updated += 1
        if not updated:
            raise Failure("the .module file does not list %s.aar" % stem)
        (folder / (stem + ".module")).write_bytes((json.dumps(document, indent=2) + "\n").encode("utf-8"))
        print(".module: size and checksums of the package updated (%d entries)" % updated)

    sums = []
    for path in sorted(folder.iterdir()):
        sums.append("%s  %s" % (sha256(path.read_bytes()), path.name))
    (folder / "SHA256SUMS").write_text("\n".join(sums) + "\n")
    print("\n".join(sums))
    print("changed files of the package: %d" % len(changed))
    for name in sorted(changed):
        print("  %s  (%d bytes, SHA-256 %s)" % (name, len(after.read(name)), sha256(after.read(name))))


if __name__ == "__main__":
    try:
        main()
    except Failure as error:
        print("ERROR: %s" % error, file=sys.stderr)
        sys.exit(1)
