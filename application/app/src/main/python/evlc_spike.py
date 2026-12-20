# EVLC: Python engine test (branch py-spike). Runs inside the separate :python process of the test app.
import os
import sys
import time


def selftest():
    started = time.time()
    lines = [
        "python " + sys.version.split()[0],
        "platform " + sys.platform,
        "pid " + str(os.getpid()) + ", uid " + str(os.getuid()),
    ]
    for name in ("ssl", "sqlite3", "json", "hashlib", "zlib", "xml.etree.ElementTree", "urllib.request",
                 "pickle", "ctypes", "socket", "re", "html.parser", "base64", "struct"):
        try:
            __import__(name)
            lines.append("ok   " + name)
        except Exception as e:
            lines.append("FAIL " + name + ": " + repr(e))
    # What can this process see? (the same user id as the app: this is the baseline that an isolated worker must improve on)
    home = os.environ.get("HOME", "")
    lines.append("HOME " + home)
    parent = os.path.dirname(home.rstrip("/")) if home else ""
    try:
        lines.append("can list " + parent + ": " + ", ".join(sorted(os.listdir(parent))[:8]))
    except Exception as e:
        lines.append("cannot list " + parent + ": " + repr(e))
    lines.append("python part took %.0f ms" % ((time.time() - started) * 1000.0))
    return "\n".join(lines)
