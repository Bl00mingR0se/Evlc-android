#!/usr/bin/env python3
"""Checks a built APK before it is published.

Usage:  python3 -I check-apk.py <apk> <expected package name>

It looks for what makes Android answer "App not installed as package appears to be invalid" (a broken zip file,
resources.arsc compressed or not aligned, no signature, a manifest with unresolved or relative names) and for what would
clash with an installed VLC (permissions, provider authorities and intent actions made from VLC's own package name).
The signature itself is verified by apksigner, which this script does not replace.
It prints what it found and exits with 1 when something is wrong. Only the Python standard library is used.
"""
import collections
import hashlib
import re
import struct
import sys
import zipfile

STABLE_VLC = re.compile(r"^org\.videolan\.vlc(\.|$)")
COMPONENTS = ("activity", "activity-alias", "service", "receiver", "provider")
PERMISSION_DEFINITIONS = ("permission", "permission-tree", "permission-group")
USES_PERMISSION = ("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")

problems = []


def problem(text):
    problems.append(text)
    print(f"::error::{text}")


# ---------------------------------------------------------------- binary AndroidManifest.xml

def decode_manifest(data):
    """The binary AndroidManifest.xml of an APK as a list of (path, attributes): the path is the tuple of element
    names from <manifest> down to the element, the attributes a dict like {"android:name": "..."}"""
    chunk_type, header_size, _ = struct.unpack_from("<HHI", data, 0)
    if chunk_type != 0x0003:
        raise ValueError("AndroidManifest.xml is not a binary XML file")
    strings, namespaces, path, elements = [], {}, [], []

    def string(index):
        return strings[index] if 0 <= index < len(strings) else None

    offset = header_size
    while offset + 8 <= len(data):
        chunk_type, chunk_header, chunk_size = struct.unpack_from("<HHI", data, offset)
        if chunk_size == 0:
            break
        if chunk_type == 0x0001:  # string pool
            count, _, flags, strings_start, _ = struct.unpack_from("<IIIII", data, offset + 8)
            utf8 = bool(flags & 0x100)
            positions = struct.unpack_from("<%dI" % count, data, offset + chunk_header)
            for position in positions:
                p = offset + strings_start + position
                if utf8:
                    length = data[p]
                    p += 1
                    if length & 0x80:
                        length = ((length & 0x7F) << 8) | data[p]
                        p += 1
                    byte_length = data[p]
                    p += 1
                    if byte_length & 0x80:
                        byte_length = ((byte_length & 0x7F) << 8) | data[p]
                        p += 1
                    strings.append(data[p:p + byte_length].decode("utf-8", "replace"))
                else:
                    length = struct.unpack_from("<H", data, p)[0]
                    p += 2
                    if length & 0x8000:
                        length = ((length & 0x7FFF) << 16) | struct.unpack_from("<H", data, p)[0]
                        p += 2
                    strings.append(data[p:p + length * 2].decode("utf-16-le", "replace"))
        elif chunk_type == 0x0100:  # start of a namespace
            prefix, uri = struct.unpack_from("<ii", data, offset + 16)
            namespaces[uri] = string(prefix)
        elif chunk_type == 0x0102:  # start of an element
            _, name, attributes_start, _, attribute_count, _, _, _ = struct.unpack_from("<iiHHHHHH", data, offset + 16)
            attributes = {}
            p = offset + 16 + attributes_start
            for _ in range(attribute_count):
                namespace, attribute_name, raw, _, _, value_type, value = struct.unpack_from("<iiiHBBI", data, p)
                p += 20
                if value_type == 0x03:
                    text = string(value)
                elif value_type == 0x12:
                    text = "true" if value else "false"
                elif value_type == 0x10:
                    text = str(struct.unpack("<i", struct.pack("<I", value))[0])
                elif value_type == 0x11:
                    text = "0x%x" % value
                elif value_type == 0x01:
                    text = "@0x%08x" % value
                elif value_type == 0x02:
                    text = "?0x%08x" % value
                else:
                    text = "<type %02x data %08x>" % (value_type, value)
                if text is None and raw >= 0:
                    text = string(raw)
                prefix = namespaces.get(namespace)
                attributes[(prefix + ":" if prefix else "") + str(string(attribute_name))] = text
            path.append(string(name))
            elements.append((tuple(path), attributes))
        elif chunk_type == 0x0103:  # end of an element
            path.pop()
        offset += chunk_size
    return elements


def check_manifest(elements, package):
    """The rules for the merged manifest. Returns the lines of the report."""
    report = []
    root = [a for p, a in elements if p == ("manifest",)]
    if not root:
        problem("the manifest has no <manifest> element")
        return report
    found = root[0].get("package")
    report.append(f"package name in the manifest: {found}")
    if found != package:
        problem(f"the package name is '{found}', expected '{package}'")

    sdk = [a for p, a in elements if p == ("manifest", "uses-sdk")]
    if sdk:
        report.append(f"minSdkVersion {sdk[0].get('android:minSdkVersion')}, targetSdkVersion {sdk[0].get('android:targetSdkVersion')}")

    components = collections.Counter()
    relative, defined, authorities, custom_uses, actions = [], [], [], [], []
    for path, attributes in elements:
        tag = path[-1]
        name = attributes.get("android:name")
        in_queries = "queries" in path  # a <provider> in <queries> only asks for the package of another app

        for key, value in attributes.items():
            if value and "${" in value:
                problem(f"<{tag}> {key}=\"{value}\" holds a manifest placeholder that was not replaced")

        if tag in COMPONENTS and not in_queries and path[:2] == ("manifest", "application"):
            components[(tag, name)] += 1
            if not name or name.startswith(".") or "." not in name:
                relative.append(f"<{tag}> {name}")
            if tag == "provider":
                for authority in (attributes.get("android:authorities") or "").split(";"):
                    if authority and not authority.startswith("@"):
                        authorities.append(authority)
        elif tag == "application" and path == ("manifest", "application"):
            if name and (name.startswith(".") or "." not in name):
                relative.append(f"<application> {name}")
        elif tag in PERMISSION_DEFINITIONS and name:
            defined.append(name)
        elif tag in USES_PERMISSION and name:
            if STABLE_VLC.match(name):
                problem(f"<{tag}> {name} is a permission of VLC itself")
            if not name.startswith("android.") and not name.startswith("com.android."):
                custom_uses.append(name)
        elif tag == "action" and name and not in_queries:
            actions.append(name)

    for text in relative:
        problem(f"the component name is not fully qualified: {text}")
    for (tag, name), count in components.items():
        if count > 1:
            problem(f"<{tag}> {name} is declared {count} times")
    # EVLC: add-on engine (branch py-spike): the main debug app and the engine (a second app of ours, application/engine-app) share ONE
    # signature permission that protects the engine's service. Both manifests declare it, so it does not matter which app is installed
    # first. It is named after the engine's package (ours as well), so these two names, and only these, are allowed here.
    base = package[:-len(".debug")] if package.endswith(".debug") else package
    engine_permissions = {base + ".engine.permission.BIND", base + ".engine.debug.permission.BIND"}
    for name in defined:
        if not name.startswith(package + ".") and name not in engine_permissions:
            problem(f"the permission {name} does not start with the package name {package}: it could clash with another app")
    if len(set(defined)) != len(defined):
        problem("a permission is defined twice")
    for authority in authorities:
        if STABLE_VLC.match(authority):
            problem(f"the provider authority {authority} is made from VLC's own package name and would clash with an installed VLC")
    if len(set(authorities)) != len(authorities):
        problem("two providers have the same authority: " + ", ".join(a for a, c in collections.Counter(authorities).items() if c > 1))
    for action in actions:
        if STABLE_VLC.match(action):
            problem(f"the intent action {action} is made from VLC's own package name and would clash with an installed VLC")

    report.append(f"components in <application>: {sum(components.values())} ({len(relative)} with a relative name)")
    report.append("permissions the app defines: " + (", ".join(sorted(defined)) or "none"))
    report.append("provider authorities: " + (", ".join(sorted(authorities)) or "none"))
    report.append("custom permissions the app uses: " + (", ".join(sorted(set(custom_uses))) or "none"))
    own_actions = sorted({a for a in actions if not a.startswith(("android.", "androidx.", "com.google.", "com.samsung."))})
    report.append("intent actions of the app's own: " + (", ".join(own_actions) or "none"))
    return report


# ---------------------------------------------------------------- the zip file

def data_offset(raw, info):
    """Where the data of a zip entry starts in the file"""
    signature = struct.unpack_from("<I", raw, info.header_offset)[0]
    if signature != 0x04034B50:
        raise ValueError(f"no local file header for {info.filename}")
    name_length, extra_length = struct.unpack_from("<HH", raw, info.header_offset + 26)
    return info.header_offset + 30 + name_length + extra_length


def signing_block_pairs(raw):
    """The ids of the pairs in the APK Signing Block (v2, v3 ...), or None when the APK has no such block"""
    end_of_directory = raw.rfind(b"PK\x05\x06")
    if end_of_directory < 0:
        return None
    directory = struct.unpack_from("<I", raw, end_of_directory + 16)[0]
    if raw[directory - 16:directory] != b"APK Sig Block 42":
        return None
    block_size = struct.unpack_from("<Q", raw, directory - 24)[0]
    position = directory - block_size  # the first pair, right after the size field that opens the block
    ids = []
    while position < directory - 24:
        length = struct.unpack_from("<Q", raw, position)[0]
        ids.append(struct.unpack_from("<I", raw, position + 8)[0])
        position += 8 + length
    return ids


def check_zip(path, raw, extract_native_libs_false):
    report = []
    with zipfile.ZipFile(path) as archive:
        infos = archive.infolist()
        names = [i.filename for i in infos]
        report.append(f"{len(infos)} entries, {len(raw)} bytes, SHA-256 {hashlib.sha256(raw).hexdigest()}")

        bad = archive.testzip()
        if bad is not None:
            problem(f"the zip entry {bad} is damaged (its CRC does not match)")
        for name, count in collections.Counter(names).items():
            if count > 1:
                problem(f"the zip entry {name} is there {count} times")
        for name in names:
            if name.startswith("/") or ".." in name.split("/"):
                problem(f"the zip entry name {name} is not allowed")
        for name in ("AndroidManifest.xml", "resources.arsc", "classes.dex"):
            if name not in names:
                problem(f"the APK has no {name}")

        if "resources.arsc" in names:
            arsc = archive.getinfo("resources.arsc")
            offset = data_offset(raw, arsc)
            report.append(f"resources.arsc: {'stored' if arsc.compress_type == zipfile.ZIP_STORED else 'COMPRESSED'}, data at {offset} (offset mod 4 = {offset % 4})")
            if arsc.compress_type != zipfile.ZIP_STORED:
                problem("resources.arsc is compressed: Android 11 and later refuse to install such an APK (target SDK 30 and up)")
            elif offset % 4:
                problem("resources.arsc is not aligned on a 4-byte boundary: Android 11 and later refuse to install such an APK")

        for info in infos:
            if info.filename.endswith(".dex") and "/" not in info.filename:
                if archive.read(info.filename)[:4] != b"dex\n":
                    problem(f"{info.filename} is not a dex file")

        libraries = [i for i in infos if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        report.append(f"native libraries: {len(libraries)} in " + (", ".join(sorted({i.filename.split('/')[1] for i in libraries})) or "no folder"))
        if extract_native_libs_false:
            for info in libraries:
                if info.compress_type != zipfile.ZIP_STORED:
                    problem(f"{info.filename} is compressed but the manifest has extractNativeLibs=false: it cannot be loaded")
                elif data_offset(raw, info) % 4096:
                    problem(f"{info.filename} does not start on a 4 KB boundary but the manifest has extractNativeLibs=false")

        v1 = [n for n in names if re.fullmatch(r"META-INF/[^/]+\.(RSA|DSA|EC)", n)]
        pairs = signing_block_pairs(raw)
        report.append(f"signature: v1 files {v1 or 'none'}; signing block pairs {[hex(i) for i in pairs] if pairs is not None else 'no block'}")
        if not v1 and not pairs:
            problem("the APK is not signed")
    return report


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    path, package = sys.argv[1], sys.argv[2]
    raw = open(path, "rb").read()
    try:
        with zipfile.ZipFile(path) as archive:
            manifest_data = archive.read("AndroidManifest.xml")
        elements = decode_manifest(manifest_data)
    except zipfile.BadZipFile as error:
        problem(f"the APK is not a valid zip file (cut off or damaged?): {error}")
        return 1
    except (KeyError, ValueError, struct.error) as error:
        problem(f"the manifest of the APK cannot be read: {error}")
        return 1
    # whether the native libraries have to be stored uncompressed depends on the manifest
    application = [a for p, a in elements if p == ("manifest", "application")]
    extract_false = bool(application) and application[0].get("android:extractNativeLibs") == "false"
    archive_report = check_zip(path, raw, extract_false)
    manifest_report = check_manifest(elements, package)
    print(f"### {path}")
    for line in archive_report + manifest_report:
        print("  " + line)
    if problems:
        print(f"{len(problems)} problem(s) found: this APK is not published")
        return 1
    print("OK: the APK has the expected package name, a sound zip structure and a manifest without clashes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
