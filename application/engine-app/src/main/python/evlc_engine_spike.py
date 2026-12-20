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

    # EVLC: the names at the top of the phone storage can be listed (found on the phone: 16 entries). What is inside the folders, and
    # whether a file can be read, is what counts: these probes look one level deeper and try to read a file.
    def inside(path):
        names = sorted(os.listdir(path))
        return str(len(names)) + " entries" + (": " + ", ".join(names[:4]) if names else "")

    for path in ("/sdcard/Download", "/sdcard/DCIM", "/sdcard/Documents", "/sdcard/Android/data", "/sdcard/Android/media", "/storage/emulated/0", "/storage/emulated/0/Download"):
        _try(lines, "list " + path, lambda path=path: inside(path))

    def read_a_file():
        for base in ("/sdcard/Download", "/sdcard/DCIM", "/sdcard/Documents", "/sdcard"):
            try:
                names = sorted(os.listdir(base))
            except Exception:
                continue
            for name in names:
                path = os.path.join(base, name)
                if os.path.isfile(path):
                    with open(path, "rb") as f:
                        return "read %d bytes of %s" % (len(f.read(16)), path)
        return "no file to try (nothing listed, or only folders)"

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
