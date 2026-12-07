#!/usr/bin/env python3
"""Small helpers for .github/scripts/stress-test.sh: read what is on the emulator's screen and what the media session says.

Commands (all print on stdout, the exit code tells whether something was found):
  find DUMP.xml [selectors]        print "X Y" (the centre of the first match), or "X Y X1 Y1 X2 Y2" with --box
  count DUMP.xml [selectors]       print how many nodes match
  texts DUMP.xml                   print the text and the description of every node that has one
  foreground DUMP.xml              print the package that owns the window on top
  mediastate PACKAGE < dumpsys     print "STATE" of the media session of PACKAGE (PLAYING, PAUSED ...) or NONE
  meminfo < dumpsys meminfo        print a one line summary (total PSS, java heap, native heap, activities, views)

Selectors for find / count (all of them must match):
  --text T     the text or the content description contains T (case does not matter), --exact asks for equality
  --id NAME    the resource id is NAME (the part after ":id/")
  --cls NAME   the class name ends with NAME
  --enabled    the node is enabled
  --below F    the centre of the node is lower than the fraction F of the screen height (0.8 = the bottom fifth)
  --nth N      take the N-th match (1 is the first)
"""
import argparse
import re
import sys
import xml.etree.ElementTree as ET

BOUNDS = re.compile(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]")

STATES = {0: "NONE", 1: "STOPPED", 2: "PAUSED", 3: "PLAYING", 4: "FAST_FORWARDING", 5: "REWINDING", 6: "BUFFERING",
          7: "ERROR", 8: "CONNECTING", 9: "SKIPPING_TO_PREVIOUS", 10: "SKIPPING_TO_NEXT", 11: "SKIPPING_TO_QUEUE_ITEM"}


def read_stdin():
    try:
        sys.stdin.reconfigure(encoding="utf-8", errors="replace")
    except (AttributeError, ValueError):
        pass
    return sys.stdin.read()


def load(path):
    """All the nodes of a uiautomator dump, [] when the file is empty or broken."""
    try:
        return list(ET.parse(path).getroot().iter("node"))
    except (ET.ParseError, OSError):
        return []


def box(node):
    m = BOUNDS.match(node.get("bounds", ""))
    if not m:
        return None
    x1, y1, x2, y2 = (int(v) for v in m.groups())
    if x2 <= x1 or y2 <= y1:
        return None
    return x1, y1, x2, y2


def screen_height(nodes):
    return max([b[3] for b in (box(n) for n in nodes) if b] or [0])


def matches(node, args):
    if args.id:
        rid = node.get("resource-id", "")
        if rid != args.id and not rid.endswith(":id/" + args.id):
            return False
    if args.text is not None:
        wanted = args.text.lower()
        seen = [node.get("text", ""), node.get("content-desc", "")]
        if args.exact:
            if not any(s.lower() == wanted for s in seen):
                return False
        elif not any(wanted in s.lower() for s in seen):
            return False
    if args.cls and not node.get("class", "").endswith(args.cls):
        return False
    if args.enabled and node.get("enabled") != "true":
        return False
    place = box(node)
    if place is None:
        return False
    if args.below is not None and args.height and (place[1] + place[3]) / 2.0 < args.below * args.height:
        return False
    return True


def found(args):
    everything = load(args.dump)
    args.height = screen_height(everything)
    return [n for n in everything if matches(n, args)]


def cmd_find(args):
    nodes = found(args)
    index = max(args.nth, 1) - 1
    if index >= len(nodes):
        return 1
    x1, y1, x2, y2 = box(nodes[index])
    cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
    print("%d %d %d %d %d %d" % (cx, cy, x1, y1, x2, y2) if args.box else "%d %d" % (cx, cy))
    return 0


def cmd_count(args):
    n = len(found(args))
    print(n)
    return 0 if n else 1


def cmd_texts(args):
    seen = []
    for node in load(args.dump):
        for key in ("text", "content-desc"):
            value = node.get(key, "").strip()
            if value and value not in seen:
                seen.append(value)
    for value in seen:
        print(value)
    return 0 if seen else 1


def cmd_foreground(args):
    # the dump lists the windows from the bottom up: the package of the last node that has one is the window on top
    package = ""
    for node in load(args.dump):
        if node.get("package"):
            package = node.get("package")
    if not package:
        return 1
    print(package)
    return 0


def cmd_mediastate(args):
    text = read_stdin().splitlines()
    wanted = "package=" + args.package
    # Android 15 prints "state=PlaybackState {state=PLAYING(3), position=..." (older versions "{state=3, ..."): both are read.
    # The first run of the stress test read only the number, so it reported NONE for an app that was playing.
    pattern = re.compile(r"state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)")
    for i, line in enumerate(text):
        # the line "package=<id>" of a session, or the header of a session ("<id>/<tag> ... (userId=0)")
        if line.strip() == wanted or (args.package + "/" in line and "userId=" in line):
            for follow in text[i + 1:i + 80]:
                m = pattern.search(follow)
                if m:
                    print(STATES.get(int(m.group(1)), "STATE_" + m.group(1)))
                    return 0
    print("NONE")
    return 1


def cmd_meminfo(args):
    text = read_stdin()

    def first(pattern):
        m = re.search(pattern, text)
        return m.group(1) if m else "?"

    total = first(r"TOTAL PSS:\s+(\d+)")
    if total == "?":
        total = first(r"\n\s*TOTAL\s+(\d+)")
    java = first(r"Java Heap:\s+(\d+)")
    native = first(r"Native Heap:\s+(\d+)")
    activities = first(r"Activities:\s+(\d+)")
    views = first(r"Views:\s+(\d+)")
    print("pss_kb=%s java_kb=%s native_kb=%s activities=%s views=%s" % (total, java, native, activities, views))
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    for name, func in (("find", cmd_find), ("count", cmd_count)):
        p = sub.add_parser(name)
        p.add_argument("dump")
        p.add_argument("--text")
        p.add_argument("--exact", action="store_true")
        p.add_argument("--id")
        p.add_argument("--cls")
        p.add_argument("--enabled", action="store_true")
        p.add_argument("--below", type=float)
        p.add_argument("--nth", type=int, default=1)
        p.add_argument("--box", action="store_true")
        p.set_defaults(func=func)
    for name, func in (("texts", cmd_texts), ("foreground", cmd_foreground)):
        p = sub.add_parser(name)
        p.add_argument("dump")
        p.set_defaults(func=func)
    p = sub.add_parser("mediastate")
    p.add_argument("package")
    p.set_defaults(func=cmd_mediastate)
    p = sub.add_parser("meminfo")
    p.set_defaults(func=cmd_meminfo)
    args = parser.parse_args()
    sys.exit(args.func(args))


if __name__ == "__main__":
    main()
