#!/usr/bin/env python3
# =====================================================================================================================
# update-site.py: keeps the button "Get the test builds" of the website on the page of the latest build
# =====================================================================================================================
#
# The website of E-VLC (the folder docs/, served by GitHub Pages) has a button "Get the test builds". After every APK build
# that published its release, the build runs this script (step "Point the website's button at the latest build" of
# .github/workflows/build.yml), so that the button leads to the page of that build: the release with the APK, its size and
# SHA-256, and the notes of the build.
#
# THE ADDRESS is not written in the workflow. The workflow asks GitHub for the address of the release it has just published
# (html_url) and hands it over with --url, so a renamed repository, or another tag name, is followed by the next build. The
# builds use one fixed tag (evlc-debug-latest; a new build replaces the release), so the page of the latest build has a fixed
# address, and most of the time the button already leads there. The script then changes nothing and makes no commit.
#
# WHEN THE ADDRESS CHANGES the script commits the new link to docs/index.html on the branch (as github-actions[bot]). The
# branch may have moved on while the build ran, so the script works on a fresh copy of the branch tip and, when the push is
# refused, fetches again and retries. A push that only changes docs/ starts no build (paths-ignore of build.yml), and a push
# with the token of a workflow starts none anyway. GitHub Pages publishes the new page by itself.
#
# WHAT IT REWRITES is only the link that sits between these two comments in docs/index.html, and only its href:
#
#     <!-- latest-build:begin (...) -->
#     <a class="button" href="https://github.com/.../releases/tag/...">Get the test builds</a>
#     <!-- latest-build:end -->
#
# The label, the style and everything else of the page are not touched. A page without the two comments, or with something
# else than exactly one link between them, is left alone and reported.
#
# USAGE
#
#   python3 -I .github/scripts/update-site.py --url https://github.com/OWNER/REPOSITORY/releases/tag/TAG [--branch master]
#   [--file docs/index.html] [--dry-run]
#   --dry-run reads the file from the working copy, prints what would change and makes no commit.
#   Exit status 0: the page is on the address now (or already was). 1: it could not be done; nothing was changed.
# =====================================================================================================================

import argparse
import html
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

BOT_NAME = "github-actions[bot]"
BOT_EMAIL = "41898282+github-actions[bot]@users.noreply.github.com"
URL_PATTERN = re.compile(r"^https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/releases/tag/[A-Za-z0-9_.-]+$")
BLOCK = re.compile(r"(?P<begin><!--\s*latest-build:begin\b[^>]*-->)(?P<body>.*?)(?P<end><!--\s*latest-build:end\s*-->)", re.S)
HREF = re.compile(r'(<a\b[^>]*?\bhref=")([^"]*)(")', re.S)
ATTEMPTS = 4


class Failure(Exception):
    """The page cannot be updated; nothing was changed."""


def say(text=""):
    print(text, flush=True)


def rewrite(text, url):
    """The page with the href of the link between the two comments set to [url]. Raises Failure if the page is not as expected."""
    block = BLOCK.search(text)
    if not block:
        raise Failure("the page has no <!-- latest-build:begin ... --> and <!-- latest-build:end --> comments")
    body = block.group("body")
    links = HREF.findall(body)
    if len(links) != 1:
        raise Failure("expected exactly one link between the latest-build comments, found %d" % len(links))
    new_body = HREF.sub(lambda found: found.group(1) + html.escape(url, quote=True) + found.group(3), body, count=1)
    return text[:block.start("body")] + new_body + text[block.end("body"):]


def git(*args, cwd=None, check=True):
    done = subprocess.run(["git"] + list(args), cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if check and done.returncode != 0:
        raise Failure("git %s failed: %s" % (" ".join(args[:2]), (done.stderr or done.stdout).strip()))
    return done


def commit_message(url):
    run = os.environ.get("GITHUB_RUN_NUMBER")
    sha = (os.environ.get("GITHUB_SHA") or "")[:7]
    where = " (run #%s, commit %s)" % (run, sha) if run and sha else ""
    return ("Website: the test builds button leads to the page of the latest build\n\n"
            "Done by the build after it published the APK%s:\n%s\n" % (where, url))


def update_branch(url, branch, file):
    """Commits the new link on the tip of [branch] and pushes it. Returns True when the page was changed."""
    last = "no attempt"
    for attempt in range(1, ATTEMPTS + 1):
        git("fetch", "--quiet", "--depth=1", "origin", branch)
        tip = git("rev-parse", "FETCH_HEAD").stdout.strip()
        current = git("show", "%s:%s" % (tip, file)).stdout
        wanted = rewrite(current, url)
        if wanted == current:
            say("The button of %s on %s (%s) already leads to %s: nothing to change." % (file, branch, tip[:7], url))
            return False
        work = tempfile.mkdtemp(prefix="site-")
        try:
            git("worktree", "add", "--quiet", "--detach", work, tip)
            with open(os.path.join(work, file), "w", encoding="utf-8", newline="") as handle:
                handle.write(wanted)
            git("add", file, cwd=work)
            git("-c", "user.name=" + BOT_NAME, "-c", "user.email=" + BOT_EMAIL, "commit", "--quiet", "-m", commit_message(url), cwd=work)
            pushed = git("push", "--quiet", "origin", "HEAD:refs/heads/" + branch, cwd=work, check=False)
            if pushed.returncode == 0:
                say("The button of %s on %s now leads to %s (attempt %d)." % (file, branch, url, attempt))
                return True
            last = (pushed.stderr or pushed.stdout).strip().splitlines()[-1:] or ["refused"]
            say("Attempt %d: the push was refused (%s)." % (attempt, last[0]))
        finally:
            git("worktree", "remove", "--force", work, check=False)
            shutil.rmtree(work, ignore_errors=True)
        if attempt < ATTEMPTS:
            time.sleep(3 * attempt)
    raise Failure("the push was refused %d times (%s)" % (ATTEMPTS, last[0] if isinstance(last, list) else last))


def main():
    parser = argparse.ArgumentParser(description="Point the button 'Get the test builds' of the website at the page of the latest build.")
    parser.add_argument("--url", required=True, help="the address of the page of the latest build (the html_url of its release)")
    parser.add_argument("--branch", default="master", help="the branch that the website is served from (default: master)")
    parser.add_argument("--file", default="docs/index.html", help="the page with the button (default: docs/index.html)")
    parser.add_argument("--dry-run", action="store_true", help="read the file from the working copy, print the change, commit nothing")
    args = parser.parse_args()
    try:
        if not URL_PATTERN.match(args.url):
            raise Failure("%r is not the address of a GitHub release page" % args.url)
        if args.dry_run:
            current = Path(args.file).read_text(encoding="utf-8")
            wanted = rewrite(current, args.url)
            say("Dry run: " + ("nothing to change." if wanted == current else "the link would change to %s" % args.url))
            return 0
        update_branch(args.url, args.branch, args.file)
        return 0
    except Failure as error:
        say("The button was NOT updated: %s" % error)
        if os.environ.get("GITHUB_ACTIONS"):
            say("::warning::The website's button 'Get the test builds' was not updated: %s" % error)
        return 1


if __name__ == "__main__":
    sys.exit(main())
