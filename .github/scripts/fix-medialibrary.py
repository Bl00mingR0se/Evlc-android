#!/usr/bin/env python3
# =====================================================================================================================
# fix-medialibrary.py - the medialibrary of the E-VLC stable build
# =====================================================================================================================
#
# WHAT THIS IS FOR
#
#   VLC for Android keeps the code of its media library in the folder "medialibrary/" of the repository: Java (the
#   classes of the app, for example org.videolan.medialibrary.interfaces.media.MediaWrapper), the JNI glue and the build
#   of the native part. The app modules do not use that folder in a release build. They take the finished package
#   org.videolan.android:medialibrary-all:<medialibraryVersion> that VideoLAN published on Maven Central, so a change in
#   medialibrary/src/**/*.java never reached the stable APK (a build that used it failed to compile: the release build
#   did not see the new function).
#
#   The stable build now uses the media library of this repository. It is made in two parts:
#
#     - the JAVA CLASSES are compiled from medialibrary/src and medialibrary/vlc4/src by Gradle
#       (./gradlew :medialibrary:bundleReleaseAar, the step "Build debug APK" of .github/workflows/build.yml);
#     - the NATIVE PART (libmla.so and libc++_shared.so of every CPU type) is the one of the published package. It is
#       VideoLAN's compiled C++ scanner. Compiling it needs the whole VLC engine of the same source revision (about one
#       to two hours per CPU type), and that engine would replace the repaired libvlc (patch-libvlc.py). It is NOT
#       changed here, so a change to the C++ code (the scanner, the parsers) cannot be made this way.
#
#   This script joins the two: it writes the package that Gradle takes for medialibrary-all into a local Maven
#   repository, build/fixed-medialibrary, which the root build.gradle.kts puts first for medialibrary-all. The package is
#   what Gradle built from this repository (classes, resources, manifest) plus the jni/ folder of the published package.
#
# WHY IT IS SAFE TO JOIN THEM
#
#   The Java classes call the native part by name (native methods, and the native code calls back into Java fields and
#   methods by name). A Java class that does not match the native library would crash at the first call. So before it
#   writes anything the script compares the classes that Gradle built with the ones in the published package, class by
#   class, reading the class files themselves (no source, no guess):
#
#     1. every class of the published package is there;
#     2. every field and method of those classes is there with the same type and the same static / not static, including
#        the private ones (the native code reaches them too); only the synthetic ones that the compiler makes up
#        (lambda$..., access$...) may differ;
#     3. the native methods are the same set, class by class (a native method that the published library does not have
#        could not be linked), and a new class has no native method;
#     4. the superclass and the interfaces of every class are the same.
#
#   Anything else (new classes, new fields, new ordinary methods) is allowed and listed in the report: that is the
#   change the repository makes. When a check fails, nothing is written, the build goes on with the published package
#   and says so ("NOT USED"), and the reason is in the report (medialibrary-fix.txt on the ci-logs branch).
#
#   The class org.videolan.medialibrary.EvlcSource exists only in the sources of this repository. The build looks for
#   it in the finished APK (--check-apk), which is the proof that the APK holds the classes of this repository.
#
#   The report also lists, with javap, the methods whose code differs from the published package. The compiler of the
#   published package is not the one of the build, so a method can differ without a change in the source: read that
#   list as "may differ", it does not decide anything.
#
# LICENSE
#
#   The media library is free software under the GNU Lesser General Public License, version 2.1 or later. The package
#   that this script writes holds the sources' classes of this repository and VideoLAN's compiled native libraries. It is
#   made inside the build and is not published separately.
#
# USAGE
#
#   python3 -I .github/scripts/fix-medialibrary.py --ours medialibrary/build/outputs/aar/medialibrary-all-<version>.aar
#       [--out build/fixed-medialibrary] [--report FILE] [--version 0.13.22-vlc4] [--published FILE.aar] [--pom-file ...]
#       [--module-file ...] [--gradle-home DIR] [--no-cache] [--rounds N] [--mirror URL ...] [--no-javap]
#   Exit status: 0 the package was written, 1 nothing was written (the published package stays in use).
#
#   python3 -I .github/scripts/fix-medialibrary.py --check-apk EVLC-Media-Player-....apk
#   says whether the APK holds the classes of this repository (EvlcSource in a classes*.dex) and the native libraries.
#   Exit status 0 only if it does.
# =====================================================================================================================

import argparse
import concurrent.futures
import hashlib
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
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
GROUP, MODULE = "org.videolan.android", "medialibrary-all"
MARKER_CLASS = "org/videolan/medialibrary/EvlcSource"       # in the sources of this repository only
NATIVE_ABIS = ("arm64-v8a", "armeabi-v7a")                  # the CPU types of the APK; the published package has more
WAIT_STEP = int(os.environ.get("MEDIALIBRARY_FIX_WAIT", "20"))   # seconds of the first wait between two rounds (tests set it low)

ACC_PUBLIC, ACC_PRIVATE, ACC_PROTECTED, ACC_STATIC = 0x0001, 0x0002, 0x0004, 0x0008
ACC_NATIVE, ACC_INTERFACE, ACC_ABSTRACT, ACC_SYNTHETIC, ACC_ENUM = 0x0100, 0x0200, 0x0400, 0x1000, 0x4000
CLASS_SHAPE = ACC_PUBLIC | ACC_INTERFACE | ACC_ABSTRACT | ACC_ENUM     # the parts of a class's flags that must stay the same

LINES = []


class Failure(Exception):
    """Something that makes the package unusable: nothing is written."""


def say(text=""):
    print(text, flush=True)
    LINES.append(text)


def annotate(level, text):
    """A line that the GitHub Actions page shows as a notice or warning (the plain text is kept in the log)."""
    if os.environ.get("GITHUB_ACTIONS"):
        print("::%s::%s" % (level, text), flush=True)


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def read_version(root):
    """The version of the media library that build.gradle.kts asks the app for (the VLC 4 line or the VLC 3 line)."""
    text = (root / "build.gradle.kts").read_text(encoding="utf-8")
    major = re.search(r"val\s+vlcMajorVersionVal\s*=\s*(\d+)", text)
    pair = re.search(r'extra\["medialibraryVersion"\]\s*=\s*if\s*\(\s*vlcMajorVersionVal\s*==\s*3\s*\)\s*"([^"]+)"\s*else\s*"([^"]+)"', text)
    if not major or not pair:
        raise Failure("cannot read medialibraryVersion in build.gradle.kts")
    return pair.group(1) if int(major.group(1)) == 3 else pair.group(2)


# ---------------------------------------------------------------------------------------------------------------------
# Downloads (the published package, when Gradle does not hold it yet)
# ---------------------------------------------------------------------------------------------------------------------

def retry_after(error):
    """The seconds that a "429 Too Many Requests" asks to wait (at most 90), 0 when it does not say."""
    try:
        return max(0, min(int(error.headers.get("Retry-After", "0")), 90))
    except (AttributeError, TypeError, ValueError):
        return 0


def download_any(urls, what, required=True, rounds=3):
    """
    The bytes of one file, asked for at each of the addresses [urls] in turn (Maven Central and the places that mirror it).
    Maven Central answers GitHub's build machines "429 Too Many Requests" now and then: the next address is tried at once,
    and after a round in which none gave the file the wait grows before the next round. When none has it after all
    rounds: a Failure if the file is [required], otherwise None.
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
    The package, the .pom and the .module of medialibrary-all that Gradle keeps in its download cache, as
    {"aar": Path, ...} with the ones that exist. Nothing is concluded from the files: the package is checked like any other.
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


# ---------------------------------------------------------------------------------------------------------------------
# Class files: just enough of the format to compare what the native code and the app can see
# ---------------------------------------------------------------------------------------------------------------------

class ClassInfo:
    def __init__(self, name, access, super_name, interfaces, fields, methods):
        self.name = name
        self.access = access
        self.super_name = super_name
        self.interfaces = interfaces
        self.fields = fields        # {(name, descriptor): access flags}
        self.methods = methods      # {(name, descriptor): access flags}


def parse_class(data):
    """The shape of a class file: its name, flags, parents, fields and methods (with their flags). Raises Failure."""
    try:
        if data[:4] != b"\xca\xfe\xba\xbe":
            raise Failure("not a class file")
        pos = 8
        count = struct.unpack_from(">H", data, pos)[0]
        pos += 2
        pool = [None] * count
        i = 1
        while i < count:
            tag = data[pos]
            pos += 1
            if tag == 1:                                    # Utf8
                length = struct.unpack_from(">H", data, pos)[0]
                pos += 2
                pool[i] = data[pos:pos + length].decode("utf-8", "replace")
                pos += length
            elif tag in (3, 4):                             # Integer, Float
                pos += 4
            elif tag in (5, 6):                             # Long, Double (take two slots)
                pos += 8
                i += 1
            elif tag == 7:                                  # Class
                pool[i] = ("class", struct.unpack_from(">H", data, pos)[0])
                pos += 2
            elif tag in (8, 16, 19, 20):                    # String, MethodType, Module, Package
                pos += 2
            elif tag in (9, 10, 11, 12, 17, 18):            # Fieldref, Methodref, InterfaceMethodref, NameAndType, Dynamic, InvokeDynamic
                pos += 4
            elif tag == 15:                                 # MethodHandle
                pos += 3
            else:
                raise Failure("unknown constant pool tag %d" % tag)
            i += 1
        access, this_index, super_index, interface_count = struct.unpack_from(">HHHH", data, pos)
        pos += 8
        interfaces = []
        for _ in range(interface_count):
            interfaces.append(pool[pool[struct.unpack_from(">H", data, pos)[0]][1]])
            pos += 2

        def members(pos):
            number = struct.unpack_from(">H", data, pos)[0]
            pos += 2
            found = {}
            for _ in range(number):
                flags, name_index, descriptor_index, attribute_count = struct.unpack_from(">HHHH", data, pos)
                pos += 8
                for _ in range(attribute_count):
                    length = struct.unpack_from(">I", data, pos + 2)[0]
                    pos += 6 + length
                found[(pool[name_index], pool[descriptor_index])] = flags
            return found, pos

        fields, pos = members(pos)
        methods, pos = members(pos)
        name = pool[pool[this_index][1]]
        super_name = pool[pool[super_index][1]] if super_index else None
        return ClassInfo(name, access, super_name, sorted(interfaces), fields, methods)
    except (IndexError, struct.error, TypeError) as error:
        raise Failure("cannot read a class file (%s)" % error)


def read_classes(jar_bytes):
    """{class name: ClassInfo} of a classes.jar, and the zip file for later use."""
    archive = zipfile.ZipFile(io.BytesIO(jar_bytes))
    if archive.testzip() is not None:
        raise Failure("classes.jar is damaged")
    found = {}
    for name in archive.namelist():
        if name.endswith(".class") and not name.startswith("META-INF/"):
            info = parse_class(archive.read(name))
            found[info.name] = info
    return found


def real(flags):
    """False for the members that the compiler makes up (lambda$..., access$...): they may differ between two compilers."""
    return not flags & ACC_SYNTHETIC


def describe(key):
    """name+descriptor of a method, name:descriptor of a field"""
    return "%s%s" % key if key[1].startswith("(") else "%s:%s" % key


def is_incidental(name, info):
    """
    Classes that the compiler or a generator makes up, which no native code and no app code names: the anonymous classes
    (Outer$1, also the helper classes of switch statements), the synthetic ones and the ones of data binding. Their
    members are not compared; one that is missing is only mentioned.
    """
    return bool(info.access & ACC_SYNTHETIC) or re.search(r"\$\d+$", name) is not None \
        or name.endswith(("/BuildConfig", "/BR")) or "/DataBinderMapperImpl" in name or "/DataBinding" in name


def compare_classes(published, ours):
    """
    The checks of the header. Returns (problems, notes): problems make the package unusable, notes list what the
    repository changes. Both are lists of text lines.
    """
    problems, notes = [], []
    for name in sorted(published):
        if is_incidental(name, published[name]):
            if name not in ours:
                notes.append("class %s of the published package is not there (made up by the compiler or a generator)" % name.replace("/", "."))
            continue
        if name not in ours:
            problems.append("class %s of the published package is missing" % name.replace("/", "."))
            continue
        old, new = published[name], ours[name]
        shown = name.replace("/", ".")
        if (old.access & CLASS_SHAPE) != (new.access & CLASS_SHAPE):
            problems.append("class %s changed its kind or visibility (flags 0x%04x -> 0x%04x)" % (shown, old.access, new.access))
        if old.super_name != new.super_name:
            problems.append("class %s has another superclass (%s -> %s)" % (shown, old.super_name, new.super_name))
        if old.interfaces != new.interfaces:
            problems.append("class %s implements other interfaces (%s -> %s)" % (shown, old.interfaces, new.interfaces))
        for kind, olds, news in (("field", old.fields, new.fields), ("method", old.methods, new.methods)):
            for key, flags in sorted(olds.items()):
                if not real(flags):
                    continue
                if key not in news:
                    problems.append("%s %s.%s is missing" % (kind, shown, describe(key)))
                elif (flags & ACC_STATIC) != (news[key] & ACC_STATIC):
                    problems.append("%s %s.%s changed between static and not static" % (kind, shown, describe(key)))
                elif kind == "method" and (flags & ACC_NATIVE) != (news[key] & ACC_NATIVE):
                    problems.append("method %s.%s changed between native and not native" % (shown, describe(key)))
            for key, flags in sorted(news.items()):
                if key not in olds and real(flags):
                    if kind == "method" and flags & ACC_NATIVE:
                        problems.append("native method %s.%s is new: the published library cannot hold it" % (shown, describe(key)))
                    else:
                        notes.append("new %s %s.%s" % (kind, shown, describe(key)))
    for name in sorted(ours):
        if name not in published and not is_incidental(name, ours[name]):
            native = [describe(k) for k, f in ours[name].methods.items() if f & ACC_NATIVE]
            if native:
                problems.append("new class %s has native methods (%s)" % (name.replace("/", "."), ", ".join(sorted(native))))
            else:
                notes.append("new class %s" % name.replace("/", "."))
    return problems, notes


# ---------------------------------------------------------------------------------------------------------------------
# javap: which methods have other code (information only)
# ---------------------------------------------------------------------------------------------------------------------

def javap_members(jar_path, class_name):
    """{member header: normalised body lines} of one class as javap prints it. The numbers of the constant pool are dropped."""
    run = subprocess.run(["javap", "-p", "-c", "-cp", str(jar_path), class_name.replace("/", ".")],
                         capture_output=True, text=True, timeout=120)
    if run.returncode != 0:
        raise Failure("javap failed for %s: %s" % (class_name, run.stderr.strip()[:200]))
    members, current = {}, None
    for line in run.stdout.splitlines():
        if not line.strip() or line.startswith("Compiled from") or line.startswith("Picked up"):
            continue
        indent = len(line) - len(line.lstrip(" "))
        text = re.sub(r"\s+", " ", re.sub(r"#\d+", "#", line)).strip()
        if indent == 2:
            current = text
            members[current] = []
        elif indent > 2 and current is not None:
            members[current].append(text)
    return members


def list_code_changes(published_jar, ours_jar, names, limit=80):
    """Report lines about the classes whose code differs from the published ones (information only; never fatal)."""
    if not shutil.which("javap"):
        return ["javap is not available: the list of changed methods is skipped"]
    out = []
    changed_classes = 0
    pairs = sorted(names)
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        futures = {n: (pool.submit(javap_members, published_jar, n), pool.submit(javap_members, ours_jar, n)) for n in pairs}
        for name in pairs:
            try:
                old, new = futures[name][0].result(), futures[name][1].result()
            except Failure as error:
                out.append("  %s: %s" % (name.replace("/", "."), error))
                continue
            only_old = sorted(k for k in old if k not in new)
            only_new = sorted(k for k in new if k not in old)
            body = sorted(k for k in old if k in new and old[k] != new[k])
            if not (only_old or only_new or body):
                continue
            changed_classes += 1
            if len(out) < limit:
                out.append("  %s: %d method(s) with other code, %d only in the repository, %d only in the published package"
                           % (name.replace("/", "."), len(body), len(only_new), len(only_old)))
                for key in body[:6]:
                    out.append("      code differs: %s" % key[:150])
    head = "classes whose code differs from the published package (the compiler may be the only reason): %d of %d" % (changed_classes, len(pairs))
    return [head] + out


# ---------------------------------------------------------------------------------------------------------------------
# The package
# ---------------------------------------------------------------------------------------------------------------------

def read_aar(data, what):
    try:
        archive = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile as error:
        raise Failure("%s is not a sound zip file (%s)" % (what, error))
    damaged = archive.testzip()
    if damaged is not None:
        raise Failure("%s is damaged (%s)" % (what, damaged))
    names = set(archive.namelist())
    for needed in ("classes.jar", "AndroidManifest.xml"):
        if needed not in names:
            raise Failure("%s has no %s" % (what, needed))
    return archive


def check_elf(entry, data):
    """The native libraries are ELF files of the CPU type that their folder says."""
    abi = entry.split("/")[1]
    want = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40)}[abi]      # ELF class, machine (EM_AARCH64, EM_ARM)
    if data[:4] != b"\x7fELF" or data[5] != 1:
        raise Failure("%s is not a little-endian ELF file" % entry)
    if data[4] != want[0] or struct.unpack_from("<H", data, 0x12)[0] != want[1]:
        raise Failure("%s is built for another CPU than %s" % (entry, abi))


def build_package(published_bytes, ours_bytes):
    """
    The package of this build: everything that Gradle built from the repository, plus the jni/ folder of the published
    package. Returns (bytes, report lines). Raises Failure when the Java classes do not match the native part.
    """
    published = read_aar(published_bytes, "the published package")
    ours = read_aar(ours_bytes, "the package built from the repository")
    lines = []

    if any(n.startswith("jni/") and not n.endswith("/") for n in ours.namelist()):
        lines.append("  (the package built from the repository has native libraries of its own: they are left out)")
    natives = [n for n in published.namelist() if n.startswith("jni/") and not n.endswith("/")]
    for abi in NATIVE_ABIS:
        entry = "jni/%s/libmla.so" % abi
        if entry not in natives:
            raise Failure("the published package has no %s" % entry)
        check_elf(entry, published.read(entry))
        lines.append("  %s: %d bytes, SHA-256 %s" % (entry, published.getinfo(entry).file_size, sha256(published.read(entry))))

    published_jar, ours_jar = published.read("classes.jar"), ours.read("classes.jar")
    old, new = read_classes(published_jar), read_classes(ours_jar)
    if MARKER_CLASS not in new:
        raise Failure("the package built from the repository has no %s: it is not made from the sources of this repository"
                      % MARKER_CLASS.replace("/", "."))
    if MARKER_CLASS in old:
        raise Failure("the published package already has %s: it cannot be told apart from the repository's" % MARKER_CLASS.replace("/", "."))
    problems, notes = compare_classes(old, new)
    lines.append("  classes: %d in the published package, %d built from the repository" % (len(old), len(new)))
    if problems:
        lines.append("  PROBLEMS (%d):" % len(problems))
        for text in problems[:40]:
            lines.append("    - " + text)
        if len(problems) > 40:
            lines.append("    ... and %d more" % (len(problems) - 40))
        raise_report = "\n".join(lines)
        raise Failure("the Java classes of the repository do not match the native part of the published package:\n%s" % raise_report)
    lines.append("  every class, field, method and native method that the published package has is there, the same way")
    lines.append("  what the repository adds (%d):" % len(notes))
    for text in notes[:60]:
        lines.append("    + " + text)
    if len(notes) > 60:
        lines.append("    ... and %d more" % (len(notes) - 60))

    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as target:
        for info in ours.infolist():
            if info.filename.startswith("jni/"):
                continue
            target.writestr(info.filename, ours.read(info.filename) if not info.is_dir() else b"",
                            compress_type=zipfile.ZIP_STORED if info.is_dir() else zipfile.ZIP_DEFLATED)
        for info in published.infolist():
            if info.filename.startswith("jni/"):
                target.writestr(info.filename, published.read(info.filename) if not info.is_dir() else b"",
                                compress_type=zipfile.ZIP_STORED if info.is_dir() else zipfile.ZIP_DEFLATED)
    return buffer.getvalue(), lines, (published_jar, ours_jar, sorted(set(old) & set(new)))


def rewrite_module_metadata(module_bytes, aar_name, aar_bytes):
    """Gradle's own metadata file lists the size and checksums of the package: this package gets its own."""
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


def minimal_pom(version, with_marker):
    """
    A .pom for the case that only the .module file could be found. Gradle reads the .module when the .pom carries the marker.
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


def check_apk(apk_path):
    """Says whether the APK holds the classes of this repository (the marker class) and the native libraries."""
    say("media library in the APK %s:" % apk_path)
    ok = True
    needle = ("L%s;" % MARKER_CLASS).encode("ascii")
    with zipfile.ZipFile(apk_path) as archive:
        names = archive.namelist()
        dexes = sorted(n for n in names if re.fullmatch(r"classes\d*\.dex", n))
        found_in = [d for d in dexes if needle in archive.read(d)]
        if found_in:
            say("  the classes of the repository: IN THE APK (%s is in %s)" % (MARKER_CLASS.replace("/", "."), ", ".join(found_in)))
        else:
            say("  the classes of the repository: NOT IN THE APK, it holds the published media library (looked in %d dex file(s))" % len(dexes))
            ok = False
        for abi in NATIVE_ABIS:
            entry = "lib/%s/libmla.so" % abi
            if entry in names:
                data = archive.read(entry)
                try:
                    check_elf("jni/%s/libmla.so" % abi, data)
                    say("  %s: %d bytes, SHA-256 %s" % (entry, len(data), sha256(data)))
                except Failure as error:
                    say("  %s: UNKNOWN (%s)" % (entry, error))
                    ok = False
            else:
                say("  %s: NOT IN THE APK" % entry)
                ok = False
    if not ok:
        annotate("warning", "the APK does not hold the media library of the repository (see the log)")
    return 0 if ok else 1


# ---------------------------------------------------------------------------------------------------------------------

def main():
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Write the media library of the repository (Java) with the native part of the published package.")
    parser.add_argument("--check-apk", metavar="APK", help="do not write anything: say whether this APK holds the classes of the repository")
    parser.add_argument("--ours", metavar="AAR", help="the package that Gradle built from the medialibrary folder (bundleReleaseAar)")
    parser.add_argument("--version", help="media library version (default: medialibraryVersion of build.gradle.kts)")
    parser.add_argument("--out", default=str(root / "build" / "fixed-medialibrary"), help="the local Maven repository to write")
    parser.add_argument("--report", help="also write the report to this file")
    parser.add_argument("--published", metavar="AAR", help="use this published package instead of the one in the Gradle cache or a download")
    parser.add_argument("--pom-file", help="use this .pom instead of the one in the Gradle cache or a download")
    parser.add_argument("--module-file", help="use this .module instead of the one in the Gradle cache or a download")
    parser.add_argument("--gradle-home", help="the Gradle user home with the download cache (default: GRADLE_USER_HOME, or ~/.gradle)")
    parser.add_argument("--no-cache", action="store_true", help="do not look in the Gradle download cache")
    parser.add_argument("--rounds", type=int, default=3, help="how many rounds of tries a download gets (default 3)")
    parser.add_argument("--mirror", action="append", metavar="URL", help="download from this Maven repository (repeat for more) instead of the default ones")
    parser.add_argument("--no-javap", action="store_true", help="do not list the methods whose code differs")
    args = parser.parse_args()

    if args.check_apk:
        status = check_apk(args.check_apk)
        if args.report:
            Path(args.report).parent.mkdir(parents=True, exist_ok=True)
            with open(args.report, "a", encoding="utf-8") as handle:
                handle.write("\n".join(LINES) + "\n")
        return status
    if not args.ours:
        parser.error("--ours (or --check-apk) is required")

    out = Path(args.out)
    scratch = out.parent / (out.name + ".tmp")
    shutil.rmtree(scratch, ignore_errors=True)

    def write_report():
        if args.report:
            Path(args.report).parent.mkdir(parents=True, exist_ok=True)
            Path(args.report).write_text("\n".join(LINES) + "\n", encoding="utf-8")

    try:
        version = args.version or read_version(root)
        stem = "%s-%s" % (MODULE, version)
        aar_name = stem + ".aar"
        say("media library %s:%s:%s" % (GROUP, MODULE, version))
        ours_path = Path(args.ours)
        if not ours_path.is_file():
            raise Failure("the package built from the repository is not there: %s" % ours_path)
        ours = ours_path.read_bytes()
        say("built from the repository: %s, %d bytes" % (ours_path, len(ours)))

        mirrors = [m.rstrip("/") for m in args.mirror] if args.mirror else MIRRORS
        base_urls = ["%s/%s/%s/%s/%s" % (m, GROUP.replace(".", "/"), MODULE, version, stem) for m in mirrors]
        cached = {} if (args.no_cache or args.published) else gradle_cache_files(version, args.gradle_home)
        if args.published:
            published = Path(args.published).read_bytes()
            say("published package: %s (%d bytes)" % (args.published, len(published)))
        elif "aar" in cached:
            published = cached["aar"].read_bytes()
            say("published package: %s, from the download cache of Gradle (%d bytes)" % (cached["aar"], len(published)))
        else:
            say("published package: not in the download cache of Gradle, downloading %s.aar" % base_urls[0])
            published = download_any([b + ".aar" for b in base_urls], aar_name, rounds=args.rounds)
            say("  %d bytes" % len(published))
            checksum = download_any([b + ".aar.sha1" for b in base_urls], aar_name + ".sha1", required=False, rounds=1)
            found = re.match(rb"\s*([0-9a-fA-F]{40})", checksum or b"")
            if found:
                if hashlib.sha1(published, usedforsecurity=False).hexdigest() != found.group(1).decode().lower():
                    raise Failure("the downloaded package does not match its SHA-1 on Maven Central")
                say("  SHA-1 matches the one on Maven Central")
            else:
                say("  (no SHA-1 file to compare with)")
        say("  SHA-256 of the published package: %s" % sha256(published))

        have_package = bool(args.published or "aar" in cached)
        small_rounds = 1 if have_package else args.rounds
        if args.pom_file:
            pom = Path(args.pom_file).read_bytes()
        elif "pom" in cached:
            pom = cached["pom"].read_bytes()
        elif args.published:
            pom = None
        else:
            pom = download_any([b + ".pom" for b in base_urls], "the .pom file", required=False, rounds=small_rounds)
        if args.module_file:
            module = Path(args.module_file).read_bytes()
        elif "module" in cached:
            module = cached["module"].read_bytes()
        elif args.pom_file or args.published:
            module = None
        else:
            module = download_any([b + ".module" for b in base_urls], "the .module file", required=False, rounds=small_rounds)
        if pom is None and module is None:
            raise Failure("neither the .pom nor the .module of %s:%s:%s could be found" % (GROUP, MODULE, version))
        if pom is None:
            say("  no .pom file: a minimal one is written next to the .module file, which carries the dependencies")
            pom = minimal_pom(version, with_marker=True)
        elif b"<artifactId>%s</artifactId>" % MODULE.encode() not in pom or version.encode() not in pom:
            raise Failure("the .pom is not the one of %s:%s:%s" % (GROUP, MODULE, version))

        say("")
        say("checks and changes:")
        package, lines, (published_jar, ours_jar, common) = build_package(published, ours)
        for line in lines:
            say(line)
        verify = zipfile.ZipFile(io.BytesIO(package))
        if verify.testzip() is not None:
            raise Failure("the package that was just made is damaged")
        for abi in NATIVE_ABIS:
            entry = "jni/%s/libmla.so" % abi
            if verify.read(entry) != zipfile.ZipFile(io.BytesIO(published)).read(entry):
                raise Failure("%s of the new package is not the published library" % entry)
        say("  the new package is complete: the classes of the repository, the native libraries of the published package")

        if not args.no_javap:
            with tempfile.TemporaryDirectory() as tmp:
                old_path, new_path = Path(tmp) / "published.jar", Path(tmp) / "repository.jar"
                old_path.write_bytes(published_jar)
                new_path.write_bytes(ours_jar)
                try:
                    for line in list_code_changes(old_path, new_path, common):
                        say(line)
                except Exception as error:      # noqa: BLE001 - the list is information only
                    say("the list of changed methods could not be made: %s" % error)

        folder = scratch / GROUP.replace(".", "/") / MODULE / version
        folder.mkdir(parents=True)
        (folder / aar_name).write_bytes(package)
        module_new = None
        if module is not None:
            try:
                module_new, count = rewrite_module_metadata(module, aar_name, package)
                say("  .module: size and checksums of the package updated (%d entries)" % count)
            except (Failure, ValueError) as error:       # not the file we know: Gradle reads the .pom alone
                say("  .module: %s; the .pom is used alone" % error)
        else:
            say("  no .module file: the .pom is used alone")
        if module_new is not None:
            (folder / ("%s.module" % stem)).write_bytes(module_new)
        else:
            pom = GRADLE_METADATA_MARK.sub(b"", pom)     # the mark tells Gradle to look for the .module file that is not there
        (folder / ("%s.pom" % stem)).write_bytes(pom)
        shutil.rmtree(out, ignore_errors=True)
        scratch.rename(out)
        say("")
        say("media library %s written to %s" % (version, out))
        annotate("notice", "media library %s: the classes of this repository with the published native part" % version)
        write_report()
        return 0
    except Failure as error:
        shutil.rmtree(scratch, ignore_errors=True)
        shutil.rmtree(out, ignore_errors=True)
        say("")
        say("NOT USED, nothing was changed: %s" % error)
        say("The build goes on with the published media library from Maven Central.")
        annotate("warning", "the media library of the repository is NOT used: %s" % str(error).splitlines()[0])
        write_report()
        return 1
    except Exception as error:      # noqa: BLE001 - a mistake in this script must never break the build
        shutil.rmtree(scratch, ignore_errors=True)
        shutil.rmtree(out, ignore_errors=True)
        say("")
        say("NOT USED, nothing was changed: unexpected %s: %s" % (type(error).__name__, error))
        say("The build goes on with the published media library from Maven Central.")
        annotate("warning", "the media library of the repository is NOT used: unexpected %s: %s" % (type(error).__name__, error))
        write_report()
        return 1


if __name__ == "__main__":
    sys.exit(main())
