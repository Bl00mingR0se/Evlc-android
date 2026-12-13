#!/usr/bin/env python3
"""Works out the version of the next build, from the builds that are published.

Every build of E-VLC has to carry a higher version than the one before it: the version name shows which build is installed,
and the version code is what Android compares to decide that an APK is an update and not a downgrade. The number is not kept
in the repository (a commit made by the build would have to be pushed back, and it would collide with the commits of the
people who work there). It is read from the releases that the builds publish. Each release has a fixed tag and holds one APK
with the version in its file name:

  stable build   4.0.<patch>          EVLC-Media-Player-4.0.7-3807000-release-universal-arm.apk           (tag evlc-release-latest)
  debug build    4.0.<patch>-dev<n>   EVLC-Media-Player-4.0.7-dev3-3807003-debug-universal-arm.apk        (tag evlc-debug-latest)

  (The stable builds from before the word "-preview" was dropped have it in the name, EVLC-Media-Player-4.0.7-preview-3807000-
  release-universal-arm.apk, and so do the first debug builds: both forms are read.)

  stable: the patch number of the published stable build plus one.
  debug:  the patch number of the published stable build (the current stable version), and <n>, counted from 1 for every
          stable version: the number of the published debug build plus one while it belongs to the same stable version, and
          1 again when the stable version has moved on.

A build that fails, or one that a newer commit replaced, publishes nothing, so the next build takes the same number again:
the numbers have no holes, and they go up by one for every build that is published. The version code (build.gradle.kts) is
3800000 + 1000 * <patch> + <n> (n is 0 for the stable builds), so it goes up with every one of these versions.

When GitHub cannot say, the number is a safe one that cannot be lower than a published one: the stable patch number is then
the number of the run (GITHUB_RUN_NUMBER, given with --fallback). A published number never is above the run number of its
own run (every published build took the number of the one before it plus one, and a run counts at least one up), so a phone
never sees a lower version, whatever went wrong. The only price is a jump in the numbers. A debug build in that situation
takes the run number as <n>, for the same reason. The patch number is never below --minimum (2: 4.0.1 was published before
the counting began).

Usage:
  next-build-number.py stable --tag evlc-release-latest [options]
  next-build-number.py debug  --tag evlc-debug-latest --stable-tag evlc-release-latest [options]

Options:
  --repository OWNER/NAME  default: GITHUB_REPOSITORY
  --series 4.0             the part of the version before the patch number
  --fallback N             the number of the run (GITHUB_RUN_NUMBER), used when GitHub cannot say
  --minimum N              the lowest patch number that may be used (default 2)
  --github-env FILE        appends ORG_GRADLE_PROJECT_evlcPatch=<patch> (and, for a debug build, ORG_GRADLE_PROJECT_evlcDev=<n>)
                           to FILE, the file GITHUB_ENV of a workflow. Gradle turns these variables into the project properties
                           evlcPatch and evlcDev, which build.gradle.kts reads.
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
MAX_PATCH = 9999
MAX_DEV = 999


def stable_patches(release, series):
    """The patch numbers in the APK file names of the stable release: EVLC-Media-Player-4.0.7-3807000-release-universal-arm.apk gives 7,
    and so does the older name with the word preview in it (...-4.0.7-preview-3807000-...)."""
    pattern = re.compile(r"^EVLC-Media-Player-" + re.escape(series) + r"\.([0-9]+)(?:-preview)?-[0-9]+-release-universal-arm\.apk$")
    found = []
    for asset in (release or {}).get("assets") or []:
        match = pattern.match(str(asset.get("name", "")))
        if match:
            found.append(int(match.group(1)))
    return found


def debug_versions(release, series):
    """(patch, n) of the APK file names of the debug release: ...-4.0.7-dev3-3807003-debug-... gives (7, 3). The names from before
    the counting (4.0.1-preview-3800071-debug) give (1, 0)."""
    pattern = re.compile(r"^EVLC-Media-Player-" + re.escape(series) + r"\.([0-9]+)(?:-dev([0-9]+)|-preview)?-[0-9]+-debug-universal-arm\.apk$")
    found = []
    for asset in (release or {}).get("assets") or []:
        match = pattern.match(str(asset.get("name", "")))
        if match:
            found.append((int(match.group(1)), int(match.group(2) or 0)))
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
    """(patch, None, explanation, used_fallback)"""
    answer = look_up(args, args.tag, args.release_json)
    numbers = stable_patches(answer[1], args.series) if answer[0] == "ok" else []
    if numbers:
        top = max(numbers)
        patch = max(top + 1, args.minimum)
        return patch, None, "the release %s holds %s.%d, so this build is %s.%d" % (args.tag, args.series, top, args.series, patch), False
    patch = max(args.fallback, args.minimum)
    return patch, None, "%s, so the number of the run is used" % describe(answer, args.tag), True


def decide_debug(args):
    """(patch, n, explanation, used_fallback)"""
    stable_answer = look_up(args, args.stable_tag, args.stable_json)
    debug_answer = look_up(args, args.tag, args.release_json)
    stable_numbers = stable_patches(stable_answer[1], args.series) if stable_answer[0] == "ok" else []
    debug_numbers = debug_versions(debug_answer[1], args.series) if debug_answer[0] == "ok" else []
    last_debug = max(debug_numbers) if debug_numbers else None

    notes = []
    if stable_numbers:
        base = max(stable_numbers)
        notes.append("the stable release %s holds %s.%d" % (args.stable_tag, args.series, base))
    else:
        base = last_debug[0] if last_debug else 1
        notes.append("%s, so the stable version is taken from the debug build (%s.%d)" % (describe(stable_answer, args.stable_tag), args.series, base))

    if last_debug:
        if base > last_debug[0]:
            patch, n = base, 1
            notes.append("the last debug build belongs to %s.%d, the stable version has moved on: a new count from 1" % (args.series, last_debug[0]))
        else:
            patch, n = last_debug[0], last_debug[1] + 1
            if last_debug[1] == 0:
                notes.append("the last debug build (%s.%d-preview) comes from before the counting" % (args.series, last_debug[0]))
            else:
                notes.append("the last debug build is %s.%d-dev%d" % (args.series, last_debug[0], last_debug[1]))
        return patch, n, "; ".join(notes) + ", so this build is %s.%d-dev%d" % (args.series, patch, n), False

    patch, n = base, max(args.fallback, 1)
    notes.append("%s, so the number of the run is used" % describe(debug_answer, args.tag))
    return patch, n, "; ".join(notes) + ": %s.%d-dev%d" % (args.series, patch, n), True


def main():
    parser = argparse.ArgumentParser(description="Works out the version of the next build (4.0.<patch>, or 4.0.<patch>-dev<n> for a debug build).")
    parser.add_argument("kind", choices=["stable", "debug"], help="the kind of build")
    parser.add_argument("--tag", required=True, help="tag of the release that holds the last published build of this kind")
    parser.add_argument("--stable-tag", default="", help="debug only: tag of the release that holds the stable build")
    parser.add_argument("--repository", default=os.environ.get("GITHUB_REPOSITORY", ""), help="OWNER/NAME (default: GITHUB_REPOSITORY)")
    parser.add_argument("--series", default="4.0", help="the part of the version before the patch number (default 4.0)")
    parser.add_argument("--fallback", type=int, default=0, help="the number of the run, used when GitHub cannot say")
    parser.add_argument("--minimum", type=int, default=2, help="the lowest patch number that may be used (default 2)")
    parser.add_argument("--github-env", default="", help="file (GITHUB_ENV) that gets ORG_GRADLE_PROJECT_evlcPatch (and evlcDev)")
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

    patch, dev, why, used_fallback = decide_stable(args) if args.kind == "stable" else decide_debug(args)

    if patch > MAX_PATCH or (dev is not None and dev > MAX_DEV):
        print("ERROR: the version %s.%d%s is out of range (patch 1 to %d, n 1 to %d): the version code scheme in build.gradle.kts has to be revised"
              % (args.series, patch, "" if dev is None else "-dev%d" % dev, MAX_PATCH, MAX_DEV), file=sys.stderr)
        return 2

    version = "%s.%d" % (args.series, patch) if dev is None else "%s.%d-dev%d" % (args.series, patch, dev)
    line = "Version of this build: %s (%s)" % (version, why)
    if used_fallback:
        print("::warning::" + line)
    print(line)
    if args.report:
        with open(args.report, "a", encoding="utf-8") as handle:
            handle.write(line + "\n")
    if args.github_env:
        with open(args.github_env, "a", encoding="utf-8") as handle:
            handle.write("ORG_GRADLE_PROJECT_evlcPatch=%d\n" % patch)
            if dev is not None:
                handle.write("ORG_GRADLE_PROJECT_evlcDev=%d\n" % dev)
    print(version)
    return 0


if __name__ == "__main__":
    sys.exit(main())
