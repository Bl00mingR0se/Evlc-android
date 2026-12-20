#!/usr/bin/env python3
"""Works out the version of the next build, from the builds that are published.

Every build of E-VLC has to carry a higher version than the one before it: the version name shows which build is installed,
and the version code is what Android compares to decide that an APK is an update and not a downgrade. The number is not kept
in the repository (a commit made by the build would have to be pushed back, and it would collide with the commits of the
people who work there). It is read from the releases that the builds publish. Each release has a fixed tag and holds one APK
with the version in its file name:

  stable build   4.<minor>.<patch>          EVLC-Media-Player-4.0.7-3807000-release-universal-arm.apk     (tag evlc-release-latest)
  debug build    4.<minor>.<patch>-dev<n>   EVLC-Media-Player-4.0.7-dev3-3807003-debug-universal-arm.apk  (tag evlc-debug-latest)

The builds are counted with one number, the build number B (1, 2, 3, ...), and the version shows it as 4.<B // 100>.<B % 100>:
the patch counts from 0 to 99 and then the minor goes up and the patch starts again at 0. Build 7 is 4.0.7, build 99 is 4.0.99,
build 100 is 4.1.0, build 101 is 4.1.1 and build 200 is 4.2.0. Everything below counts in B, so the roll of the minor needs
no special case.

  (The stable builds from before the word "-preview" was dropped have it in the name, EVLC-Media-Player-4.0.7-preview-3807000-
  release-universal-arm.apk, and so do the first debug builds: both forms are read.)

  stable: the build number of the published stable build plus one.
  debug:  the build number of the published stable build (the current stable version), and <n>, counted from 1 for every
          stable version: the number of the published debug build plus one while it belongs to the same stable version, and
          1 again when the stable version has moved on.

A build that fails, or one that a newer commit replaced, publishes nothing, so the next build takes the same number again:
the numbers have no holes, and they go up by one for every build that is published. The version code (build.gradle.kts) is
3800000 + 1000 * B + <n> (n is 0 for the stable builds), so it goes up with every one of these versions, also when the minor
goes up (4.0.99 is 3899000, 4.1.0 is 3900000).

When GitHub cannot say, the number is a safe one that cannot be lower than a published one: the stable build number is then
the number of the run (GITHUB_RUN_NUMBER, given with --fallback). A published number never is above the run number of its
own run (every published build took the number of the one before it plus one, and a run counts at least one up), so a phone
never sees a lower version, whatever went wrong. The only price is a jump in the numbers. A debug build in that situation
takes the run number as <n>, for the same reason. The build number is never below --minimum (2: 4.0.1 was published before
the counting began).

Usage:
  next-build-number.py stable --tag evlc-release-latest [options]
  next-build-number.py debug  --tag evlc-debug-latest --stable-tag evlc-release-latest [options]

Options:
  --repository OWNER/NAME  default: GITHUB_REPOSITORY
  --series 4               the major version, the part of the version before the first dot
  --fallback N             the number of the run (GITHUB_RUN_NUMBER), used when GitHub cannot say
  --minimum N              the lowest build number that may be used (default 2)
  --github-env FILE        appends ORG_GRADLE_PROJECT_evlcBuild=<B> (and, for a debug build, ORG_GRADLE_PROJECT_evlcDev=<n>)
                           to FILE, the file GITHUB_ENV of a workflow. Gradle turns these variables into the project properties
                           evlcBuild and evlcDev, which build.gradle.kts reads.
  --report FILE            appends what was decided, and why, to FILE (the CI log that is published to the ci-logs branch)

Only for testing: --release-json FILE and --stable-json FILE read the answers of GitHub from files (the JSON of
GET /repos/OWNER/NAME/releases/tags/TAG for --tag and for --stable-tag), and --retry-wait SECONDS sets the wait between two tries.

The version goes to the standard output as the last line, the explanation before it. The exit code is 0 whenever a version was
worked out. Only the standard library is used. The GitHub CLI (gh) asks GitHub, with the token of the workflow (GH_TOKEN).
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time

TRIES = 4
PER_MINOR = 100  # the patch number counts 0 to 99, then the minor version goes up
MAX_BUILD = 9999
MAX_DEV = 999


def version_text(series, build):
    """The version of a build number: 99 is 4.0.99, 100 is 4.1.0, 101 is 4.1.1."""
    return "%s.%d.%d" % (series, build // PER_MINOR, build % PER_MINOR)


def stable_builds(release, series):
    """The build numbers in the APK file names of the stable release: EVLC-Media-Player-4.0.7-3807000-release-universal-arm.apk gives 7,
    ...-4.1.0-3900000-release-... gives 100, and the older name with the word preview in it (...-4.0.7-preview-3807000-...)
    gives 7 too."""
    pattern = re.compile(r"^EVLC-Media-Player-" + re.escape(series) + r"\.([0-9]+)\.([0-9]+)(?:-preview)?-[0-9]+-release-(?:universal-arm|arm64-v8a|armeabi-v7a)\.apk$")
    found = []
    for asset in (release or {}).get("assets") or []:
        match = pattern.match(str(asset.get("name", "")))
        if match:
            found.append(int(match.group(1)) * PER_MINOR + int(match.group(2)))
    return found


def debug_versions(release, series):
    """(build number, n) of the APK file names of the debug release: ...-4.0.7-dev3-3807003-debug-... gives (7, 3) and
    ...-4.1.0-dev2-3900002-debug-... gives (100, 2). The names from before the counting (4.0.1-preview-3800071-debug) give (1, 0)."""
    pattern = re.compile(r"^EVLC-Media-Player-" + re.escape(series) + r"\.([0-9]+)\.([0-9]+)(?:-dev([0-9]+)|-preview)?-[0-9]+-debug-(?:universal-arm|arm64-v8a|armeabi-v7a)\.apk$")
    found = []
    for asset in (release or {}).get("assets") or []:
        match = pattern.match(str(asset.get("name", "")))
        if match:
            found.append((int(match.group(1)) * PER_MINOR + int(match.group(2)), int(match.group(3) or 0)))
    return found


def ask_github(repository, tag, retry_wait):
    """('ok', release), ('missing', None) when there is no release with that tag, or ('error', reason) after TRIES tries."""
    reason = ""
    for attempt in range(1, TRIES + 1):
        try:
            run = subprocess.run(["gh", "api", "repos/%s/releases/tags/%s" % (repository, tag)], capture_output=True, text=True, timeout=120)
        except (OSError, subprocess.TimeoutExpired) as error:
            reason = "gh could not be run: %s" % error
        else:
            if run.returncode == 0:
                try:
                    return "ok", json.loads(run.stdout)
                except ValueError as error:
                    reason = "GitHub did not send JSON: %s" % error
            else:
                text = (run.stderr or run.stdout or "").strip()
                if "HTTP 404" in text or "Not Found" in text:
                    return "missing", None
                reason = text.splitlines()[-1] if text else "gh stopped with exit code %d" % run.returncode
        if attempt < TRIES:
            time.sleep(retry_wait)
    return "error", reason


def look_up(args, tag, json_file):
    """The answer about one release: a file for the tests, GitHub otherwise. (status, release or reason)"""
    if json_file:
        with open(json_file, encoding="utf-8") as handle:
            return "ok", json.load(handle)
    if not args.repository:
        print("ERROR: no repository: give --repository OWNER/NAME or set GITHUB_REPOSITORY", file=sys.stderr)
        sys.exit(2)
    return ask_github(args.repository, tag, args.retry_wait)


def describe(answer, tag):
    """Why a release told nothing: used in the explanation."""
    status, value = answer
    if status == "missing":
        return "there is no release %s" % tag
    if status == "error":
        return "GitHub could not be asked about the release %s (%s)" % (tag, value)
    return "the release %s holds no APK that is named like a build" % tag


def decide_stable(args):
    """(build number, None, explanation, used_fallback)"""
    answer = look_up(args, args.tag, args.release_json)
    numbers = stable_builds(answer[1], args.series) if answer[0] == "ok" else []
    if numbers:
        top = max(numbers)
        build = max(top + 1, args.minimum)
        return build, None, "the release %s holds %s, so this build is %s" % (args.tag, version_text(args.series, top), version_text(args.series, build)), False
    build = max(args.fallback, args.minimum)
    return build, None, "%s, so the number of the run is used" % describe(answer, args.tag), True


def decide_debug(args):
    """(build number, n, explanation, used_fallback)"""
    stable_answer = look_up(args, args.stable_tag, args.stable_json)
    debug_answer = look_up(args, args.tag, args.release_json)
    stable_numbers = stable_builds(stable_answer[1], args.series) if stable_answer[0] == "ok" else []
    debug_numbers = debug_versions(debug_answer[1], args.series) if debug_answer[0] == "ok" else []
    last_debug = max(debug_numbers) if debug_numbers else None

    notes = []
    if stable_numbers:
        base = max(stable_numbers)
        notes.append("the stable release %s holds %s" % (args.stable_tag, version_text(args.series, base)))
    else:
        base = last_debug[0] if last_debug else 1
        notes.append("%s, so the stable version is taken from the debug build (%s)" % (describe(stable_answer, args.stable_tag), version_text(args.series, base)))

    if last_debug:
        if base > last_debug[0]:
            build, n = base, 1
            notes.append("the last debug build belongs to %s, the stable version has moved on: a new count from 1" % version_text(args.series, last_debug[0]))
        else:
            build, n = last_debug[0], last_debug[1] + 1
            if last_debug[1] == 0:
                notes.append("the last debug build (%s-preview) comes from before the counting" % version_text(args.series, last_debug[0]))
            else:
                notes.append("the last debug build is %s-dev%d" % (version_text(args.series, last_debug[0]), last_debug[1]))
        return build, n, "; ".join(notes) + ", so this build is %s-dev%d" % (version_text(args.series, build), n), False

    build, n = base, max(args.fallback, 1)
    notes.append("%s, so the number of the run is used" % describe(debug_answer, args.tag))
    return build, n, "; ".join(notes) + ": %s-dev%d" % (version_text(args.series, build), n), True


def main():
    parser = argparse.ArgumentParser(description="Works out the version of the next build (4.<minor>.<patch>, or 4.<minor>.<patch>-dev<n> for a debug build).")
    parser.add_argument("kind", choices=["stable", "debug"], help="the kind of build")
    parser.add_argument("--tag", required=True, help="tag of the release that holds the last published build of this kind")
    parser.add_argument("--stable-tag", default="", help="debug only: tag of the release that holds the stable build")
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", ""), help="OWNER/NAME (default: GITHUB_REPOSITORY)")
    parser.add_argument("--series", default="4", help="the major version, the part before the first dot (default 4)")
    parser.add_argument("--fallback", type=int, default=0, help="the number of the run, used when GitHub cannot say")
    parser.add_argument("--minimum", type=int, default=2, help="the lowest build number that may be used (default 2)")
    parser.add_argument("--github-env", default="", help="file (GITHUB_ENV) that gets ORG_GRADLE_PROJECT_evlcBuild (and evlcDev)")
    parser.add_argument("--report", default="", help="file that gets one line about the decision")
    parser.add_argument("--release-json", default="", help="testing: the answer of GitHub about --tag, read from this file")
    parser.add_argument("--stable-json", default="", help="testing: the answer of GitHub about --stable-tag, read from this file")
    parser.add_argument("--retry-wait", type=float, default=10.0, help="seconds between two tries to ask GitHub")
    args = parser.parse_args()

    if args.minimum < 1 or args.fallback < 0:
        print("ERROR: --minimum must be at least 1 and --fallback cannot be negative", file=sys.stderr)
        return 2
    if args.kind == "debug" and not args.stable_tag:
        print("ERROR: a debug build needs --stable-tag", file=sys.stderr)
        return 2

    build, dev, why, used_fallback = decide_stable(args) if args.kind == "stable" else decide_debug(args)

    if build > MAX_BUILD or (dev is not None and dev > MAX_DEV):
        print("ERROR: the version %s%s is out of range (build number 1 to %d, n 1 to %d): the version code scheme in build.gradle.kts has to be revised"
              % (version_text(args.series, build), "" if dev is None else "-dev%d" % dev, MAX_BUILD, MAX_DEV), file=sys.stderr)
        return 2

    version = version_text(args.series, build) if dev is None else "%s-dev%d" % (version_text(args.series, build), dev)
    line = "Version of this build: %s (%s)" % (version, why)
    if used_fallback:
        print("::warning::" + line)
    print(line)
    if args.report:
        with open(args.report, "a", encoding="utf-8") as handle:
            handle.write(line + "\n")
    if args.github_env:
        with open(args.github_env, "a", encoding="utf-8") as handle:
            handle.write("ORG_GRADLE_PROJECT_evlcBuild=%d\n" % build)
            if dev is not None:
                handle.write("ORG_GRADLE_PROJECT_evlcDev=%d\n" % dev)
    print(version)
    return 0


if __name__ == "__main__":
    sys.exit(main())
