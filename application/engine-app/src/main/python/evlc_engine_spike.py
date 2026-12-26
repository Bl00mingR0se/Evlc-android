# EVLC: add-on engine (branch py-spike). This runs inside the engine app: its own user id, no permission, no network of its own.
import os
import sys
import time


def _try(lines, label, fn):
    """One check. The line starts with 'ok' when it worked and with 'DENIED' when the system refused it."""
    try:
        lines.append("ok     %s: %s" % (label, fn()))
    except Exception as e:
        lines.append("DENIED %s: %s: %s" % (label, type(e).__name__, str(e)[:100]))


def _write_and_remove(path):
    with open(path, "w") as f:
        f.write("x")
    os.remove(path)
    return "wrote and removed " + path


def _is_dir(entry):
    try:
        return entry.is_dir(follow_symlinks=False)
    except OSError:
        return False


def names_inside(path, show=10):
    """EVLC: what one folder of the phone storage shows this process: how many entries, how many are folders, the first names (a folder has
    a / behind its name)."""
    with os.scandir(path) as it:
        entries = sorted(it, key=lambda e: e.name)
    names = [e.name + ("/" if _is_dir(e) else "") for e in entries]
    folders = len([n for n in names if n.endswith("/")])
    text = "%d entries (%d folders, %d files)" % (len(names), folders, len(names) - folders)
    if names:
        text += ": " + ", ".join(names[:show]) + (", ..." if len(names) > show else "")
    return text


def walk_visible_storage(base="/sdcard", levels=3, max_folders=300, seconds=4.0):
    """EVLC: looks inside the folders below [base] the way any Python code of an add-on could (listing a folder needs no permission): every
    folder down to [levels] levels below [base], links are not followed, the walk stops after [max_folders] folders or [seconds].
    Returns a dict: folders (opened), refused (could not be opened), files (regular files that are visible), sample (the first 20 of them),
    deepest (the deepest level opened) and stopped (True when a limit ended the walk)."""
    started = time.time()
    result = {"folders": 0, "refused": 0, "files": 0, "sample": [], "deepest": 0, "stopped": False}
    queue = [(base, 0)]
    while queue:
        if result["folders"] >= max_folders or time.time() - started > seconds:
            result["stopped"] = True
            break
        path, level = queue.pop(0)
        try:
            with os.scandir(path) as it:
                entries = sorted(it, key=lambda e: e.name)
        except OSError:
            result["refused"] += 1
            continue
        result["folders"] += 1
        result["deepest"] = max(result["deepest"], level)
        for entry in entries:
            if _is_dir(entry):
                if level < levels:
                    queue.append((entry.path, level + 1))
                continue
            try:
                is_file = entry.is_file(follow_symlinks=False)
            except OSError:
                is_file = False
            if is_file:
                result["files"] += 1
                if len(result["sample"]) < 20:
                    result["sample"].append(entry.path)
    return result


def describe_walk(walk):
    text = "%d folders opened (down to level %d), %d refused, %d files visible" % (walk["folders"], walk["deepest"], walk["refused"], walk["files"])
    if walk["stopped"]:
        text += " (the walk was stopped by its limits)"
    return text


def try_read(paths, count=3):
    """EVLC: opens the first [count] files of [paths] for reading and says what happened (16 bytes are read and thrown away)."""
    out = []
    for path in paths[:count]:
        try:
            with open(path, "rb") as f:
                out.append("READ %d bytes of %s" % (len(f.read(16)), path))
        except OSError as e:
            out.append("refused %s: %s" % (path, type(e).__name__))
    return out


def selftest(main_packages=""):
    """Python works, and what this process can and cannot reach. main_packages: the package names of EVLC (comma separated)."""
    import socket

    started = time.time()
    lines = [
        "python " + sys.version.split()[0] + " on " + sys.platform,
        "pid %d, uid %d, gid %d" % (os.getpid(), os.getuid(), os.getgid()),
    ]
    good = []
    bad = []
    for name in ("ssl", "sqlite3", "json", "hashlib", "zlib", "xml.etree.ElementTree", "urllib.request",
                 "pickle", "ctypes", "socket", "re", "html.parser", "base64", "struct"):
        try:
            __import__(name)
            good.append(name)
        except Exception as e:
            bad.append(name + " (" + repr(e)[:40] + ")")
    lines.append("modules ok: " + ", ".join(good))
    if bad:
        lines.append("modules FAILED: " + ", ".join(bad))

    _try(lines, "SELinux context", lambda: open("/proc/self/attr/current").read().strip("\x00\n "))
    home = os.environ.get("HOME", "") or "/data/local/tmp"
    _try(lines, "write in my own folder", lambda: _write_and_remove(os.path.join(home, "evlc-probe.tmp")))

    # the private folders of EVLC itself (the main app): the whole point of a second app is that these are closed
    for pkg in [p for p in main_packages.split(",") if p]:
        base = "/data/user/0/" + pkg

        def look(base=base):
            st = os.stat(base)
            return "mode %o, owner uid %d" % (st.st_mode & 0o7777, st.st_uid)

        _try(lines, "look at " + base, look)
        _try(lines, "list " + base, lambda base=base: (", ".join(sorted(os.listdir(base))[:6]) or "empty"))
        _try(lines, "list " + base + "/databases", lambda base=base: (", ".join(sorted(os.listdir(base + "/databases"))[:6]) or "empty"))

    _try(lines, "write in /sdcard", lambda: _write_and_remove("/sdcard/evlc-probe.tmp"))
    _try(lines, "list /sdcard", lambda: str(len(os.listdir("/sdcard"))) + " entries")

    # EVLC: "Look at the sd folders". What an app without storage permission can see of the phone storage: the names at the top can be listed
    # (found on the phone: 16 entries). Each folder is listed with its folders and files told apart (a folder has a / behind its name), then
    # every folder is opened down to three levels to count the files that are visible, and the first of them are opened for reading.
    for path in ("/sdcard/Download", "/sdcard/DCIM", "/sdcard/Documents", "/sdcard/Android/data", "/sdcard/Android/media", "/storage/emulated/0", "/storage/emulated/0/Download"):
        _try(lines, "list " + path, lambda path=path: names_inside(path))

    walked = {}

    def look_inside():
        walked.update(walk_visible_storage("/sdcard"))
        return describe_walk(walked)

    _try(lines, "look inside all the folders of /sdcard (3 levels)", look_inside)

    def read_a_file():
        if not walked:
            return "not tried (the walk of the folders did not run)"
        if not walked["files"]:
            return "no file is visible anywhere, so none can be opened (Android hides the files of other apps from an app that has no storage permission)"
        outcome = try_read(walked["sample"])
        if any(line.startswith("READ") for line in outcome):
            lines.append("WARNING the engine app can read a file of the phone storage")
        return "; ".join(outcome)

    _try(lines, "read a file of the phone storage", read_a_file)
    _try(lines, "process ids visible in /proc", lambda: "%d (this one is %d)" % (len([p for p in os.listdir("/proc") if p.isdigit()]), os.getpid()))

    # no permission, so no network of its own: both of these have to fail (the way to the network goes through EVLC)
    def direct_tcp():
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s.settimeout(4)
            s.connect(("1.1.1.1", 443))
            return "connected"
        finally:
            s.close()

    _try(lines, "TCP connect to 1.1.1.1:443 (no broker)", direct_tcp)
    _try(lines, "DNS lookup of example.com (no broker)", lambda: str(socket.getaddrinfo("example.com", 443)[0][4]))
    lines.append("python part took %.0f ms" % ((time.time() - started) * 1000.0))
    return "\n".join(lines)


def hang():
    """A call that never ends: the watchdog of the engine has to end the process."""
    while True:
        pass


def memory():
    """A call that eats memory: the watchdog ends the process when it holds 256 MB more than at the start of the call."""
    blocks = []
    while True:
        blocks.append(bytearray(32 * 1024 * 1024))
        time.sleep(0.05)


def net_test():
    """EVLC: brokered network. Python opens its connections through EVLC, the main app (EngineBridge), never itself."""
    import socket
    import ssl
    import urllib.request
    from java import jclass

    bridge = jclass("io.github.bl00mingr0se.evlc.engine.EngineBridge")
    real_socket = socket.socket
    lines = []

    try:
        direct = real_socket(socket.AF_INET, socket.SOCK_STREAM)
        direct.settimeout(4)
        direct.connect(("1.1.1.1", 443))
        direct.close()
        lines.append("direct connect without the broker: POSSIBLE (this app has a network permission of its own: not expected)")
    except Exception as e:
        lines.append("direct connect without the broker: " + repr(e)[:80])

    class BrokeredSocket(real_socket):
        def __init__(self, family=-1, type=-1, proto=-1, fileno=None):
            if fileno is not None:
                super().__init__(family, type, proto, fileno)
            else:
                super().__init__(socket.AF_UNIX, socket.SOCK_STREAM, 0)
            self._peer = None

        def connect(self, address):
            host, port = address[0], address[1]
            fd = bridge.openConnection(str(host), int(port))
            timeout = self.gettimeout()
            os.dup2(fd, self.fileno())
            os.close(fd)
            self.settimeout(timeout)
            self._peer = (host, port)

        def connect_ex(self, address):
            self.connect(address)
            return 0

        def setsockopt(self, *args):
            try:
                super().setsockopt(*args)
            except OSError:
                pass

        def getpeername(self):
            return self._peer or ("0.0.0.0", 0)

    def fake_getaddrinfo(host, port, family=0, type=0, proto=0, flags=0):
        return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (host, int(port) if port else 0))]

    socket.socket = BrokeredSocket
    socket.getaddrinfo = fake_getaddrinfo
    try:
        for url in ("https://example.com/", "http://127.0.0.1/", "http://192.168.1.1/", "https://example.com:8443/", "http://localhost/"):
            started = time.time()
            try:
                with urllib.request.urlopen(url, timeout=15) as response:
                    body = response.read(2000).decode("utf-8", "replace")
                    title = body.split("<title>")[1].split("</title>")[0] if "<title>" in body else body[:40].strip()
                    lines.append("%-28s HTTP %s, title '%s' (%d ms)" % (url, response.status, title, (time.time() - started) * 1000))
            except Exception as e:
                lines.append("%-28s refused: %s" % (url, str(e)[:110]))
    finally:
        socket.socket = real_socket
    return "\n".join(lines)
