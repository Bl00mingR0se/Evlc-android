#!/usr/bin/env python3
"""Stops the build when a file that spells out the application ID disagrees with build.gradle.kts.

The application ID is set once, in build.gradle.kts (extra["appId"]), and the build files read it from there. A few files
cannot: the shortcuts and the search suggestions of the app, buildsystem/compile.sh and the fastlane files spell it out.
A wrong value in them does not fail the build by itself (a shortcut with another targetPackage does nothing, search
suggestions with another authority are not recognised), so this finds it before the build starts.

Run from anywhere:  python3 -I .github/scripts/check-app-id.py
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
problems = 0


def fail(path, message):
    global problems
    problems += 1
    print(f"::error file={path}::{message}")


def text(path):
    return (ROOT / path).read_text(encoding="utf-8")


match = re.search(r'^extra\["appId"\]\s*=\s*"([^"]*)"', text("build.gradle.kts"), re.M)
if not match:
    print('::error file=build.gradle.kts::extra["appId"] was not found')
    sys.exit(1)
app_id = match.group(1)
print(f"application ID: {app_id} (the debug build adds .debug: {app_id}.debug)")

if not re.fullmatch(r"[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+", app_id):
    fail("build.gradle.kts", f"'{app_id}' is not a valid application ID: lowercase letters, digits and _, in at least two parts")
if app_id.startswith("org.videolan."):
    fail("build.gradle.kts", "the application ID must not start with org.videolan: that is VLC's own, so E-VLC could not be installed next to it")

# Every build file must take the ID from build.gradle.kts, none may spell it out
literal = re.compile(r'\bapplicationId\s*=\s*"')
for folder in ("application", "build-logic"):
    for path in sorted((ROOT / folder).rglob("*.gradle.kts")):
        relative = path.relative_to(ROOT).as_posix()
        if "/build/" in relative:
            continue
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if literal.search(line):
                fail(relative, f"line {number} sets applicationId to a literal text; it must come from build.gradle.kts (appIdVal)")


def must_all_be(path, pattern, expected, what):
    values = set(re.findall(pattern, text(path)))
    if not values:
        fail(path, f"no {what} found")
    for value in sorted(values):
        if value != expected:
            fail(path, f"{what} is '{value}', it must be '{expected}'")


# The files that spell the ID out. The debug build has the ID + ".debug", and its own copy of both files
shortcut = r'android:targetPackage="([^"]*)"'
suggestions = r'android:searchSuggestIntentData="content://([^/"]*)/'
must_all_be("application/vlc-android/res/xml/shortcuts.xml", shortcut, app_id, "targetPackage")
must_all_be("application/vlc-android/flavors/debug/res/xml/shortcuts.xml", shortcut, app_id + ".debug", "targetPackage")
must_all_be("application/vlc-android/res/xml/searchable.xml", suggestions, app_id + ".tv", "authority of the search suggestions")
must_all_be("application/vlc-android/flavors/debug/res/xml/searchable.xml", suggestions, app_id + ".debug.tv", "authority of the search suggestions")

# The authority of the search suggestions comes from tv_provider_authority: it must end in .tv in both build types
gradle = text("application/vlc-android/build.gradle.kts")
for needle in ('"tv_provider_authority", "$appIdVal.tv"', '"tv_provider_authority", "$appIdVal.debug.tv"'):
    if needle not in gradle:
        fail("application/vlc-android/build.gradle.kts", f"{needle} was not found: the two search suggestion files above expect it")

# Scripts: they must name the ID, and no ID of the past
for path in ("buildsystem/compile.sh", "buildsystem/automation/fastlane/Appfile", "buildsystem/automation/fastlane/Screengrabfile"):
    content = text(path)
    if app_id not in content:
        fail(path, f"does not mention the application ID {app_id}")
    for old in ("org.videolan.vlc.debug", "org.medialand"):
        if old in content:
            fail(path, f"still names the application ID '{old}'")

if problems:
    print(f"{problems} problem(s): the files above disagree with the application ID in build.gradle.kts")
    sys.exit(1)
print("OK: every file that spells out the application ID agrees with build.gradle.kts")
