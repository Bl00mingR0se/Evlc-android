#!/usr/bin/env python3
"""Hides web addresses in a log before it is published on the public "stress-test" branch.

The stress test plays channels of a public playlist; the addresses of those streams (and any token inside them) have no
place in a public repository. Every address is replaced by <url-xxxxxxxx>, where xxxxxxxx is a short hash, so that the
same address can still be recognised in several lines. Only the addresses of the test itself are kept.

Usage:  stress_redact.py [FILE ...]      (reads standard input when no file is given; writes to standard output)
"""
import hashlib
import re
import sys

# Addresses that belong to the test and may stay readable
KEEP = (
    "http://10.0.2.2:",
    "https://raw.githubusercontent.com/doms9/iptv/",
    "https://test-videos.co.uk/",
    "https://download.blender.org/",
    "https://incompetech.com/",
    "https://github.com/Bl00mingR0se/",
)

URL = re.compile(r"(?i)\b(?:https?|httplive|rtsp|rtmps?|rtmpe|rtp|udp|mmsh?|ftps?|sftp|smb|icyx)://[^\s\"'<>\\]+")


def hide(match):
    url = match.group(0)
    if url.startswith(KEEP):
        return url
    return "<url-%s>" % hashlib.sha1(url.encode("utf-8", "replace")).hexdigest()[:8]


def run(stream, out):
    for line in stream:
        out.write(URL.sub(hide, line))


def main():
    for stream in (sys.stdin, sys.stdout):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass
    out = sys.stdout
    if len(sys.argv) > 1:
        for path in sys.argv[1:]:
            try:
                with open(path, "r", encoding="utf-8", errors="replace") as fh:
                    run(fh, out)
            except OSError as error:
                sys.stderr.write("stress_redact: %s\n" % error)
    else:
        run(sys.stdin, out)


if __name__ == "__main__":
    main()
