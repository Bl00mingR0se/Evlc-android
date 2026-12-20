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


def net_test():
    """EVLC: brokered network. Python opens its connections through the main process (WorkerBridge), never itself."""
    import socket
    import ssl
    import urllib.request
    from java import jclass

    bridge = jclass("org.videolan.mobile.app.spike.WorkerBridge")
    real_socket = socket.socket
    lines = []

    try:
        direct = real_socket(socket.AF_INET, socket.SOCK_STREAM)
        direct.settimeout(4)
        direct.connect(("1.1.1.1", 443))
        direct.close()
        lines.append("direct connect without the broker: possible (this process has the app's network permission)")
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
