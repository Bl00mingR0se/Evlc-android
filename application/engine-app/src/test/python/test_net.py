# EVLC: add-on engine. Tests of evlc_kodi.net: while an add-on runs, its sockets are opened by the host (EVLC), the engine itself never
# resolves a name or opens a connection. Run with Python 3.11 and 3.13:
#   python3.13 -I application/engine-app/src/test/python/test_net.py
import json
import os
import shutil
import socket
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import core, engine, net  # noqa: E402

REAL_SOCKET = socket.socket
REAL_GETADDRINFO = socket.getaddrinfo


class Server:
    """What EVLC is for the tests: answers a connection request with one end of a socket pair; a thread answers the HTTP request on the other."""

    def __init__(self, body=b"hello from EVLC", refuse=()):
        self.body = body
        self.refuse = refuse
        self.opened = []
        self.requests = []
        self.threads = []

    def open(self, host, port):
        self.opened.append((host, port))
        if host in self.refuse:
            raise ConnectionRefusedError("refused by the test host")
        a, b = socket.socketpair()
        fd = a.detach()
        t = threading.Thread(target=self._serve, args=(b,), daemon=True)
        t.start()
        self.threads.append(t)
        return fd

    def _serve(self, conn):
        with conn:
            data = b""
            while b"\r\n\r\n" not in data:
                chunk = conn.recv(4096)
                if not chunk:
                    return
                data += chunk
            self.requests.append(data.split(b"\r\n")[0].decode())
            head = b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: " + str(len(self.body)).encode() + b"\r\nConnection: close\r\n\r\n"
            conn.sendall(head + self.body)


class TestHost(core.Host):
    def __init__(self, server):
        self.server = server

    def call(self, op, args):
        return None

    def open_connection(self, host, port):
        return self.server.open(host, port)


class FakeBridge:
    """The Java side: hostCall(op, argsJson) and openConnection(host, port)."""

    def __init__(self, server, fail=None):
        self.server = server
        self.fail = fail

    def hostCall(self, op, args_json):
        return "null"

    def openConnection(self, host, port):
        if self.fail:
            raise self.fail
        return self.server.open(host, port)


class NetTest(unittest.TestCase):
    def tearDown(self):
        net.uninstall()
        self.assertIs(socket.socket, REAL_SOCKET)

    def test_http_goes_through_the_host(self):
        server = Server()
        net.install(TestHost(server))
        with urllib.request.urlopen("http://addon.test/page?x=1", timeout=5) as r:
            self.assertEqual(r.status, 200)
            self.assertEqual(r.read(), b"hello from EVLC")
        self.assertEqual(server.opened, [("addon.test", 80)])
        self.assertEqual(server.requests, ["GET /page?x=1 HTTP/1.1"])

    def test_the_port_of_the_address_is_asked_for(self):
        server = Server()
        net.install(TestHost(server))
        with urllib.request.urlopen("http://addon.test:8080/", timeout=5) as r:
            r.read()
        self.assertEqual(server.opened, [("addon.test", 8080)])

    def test_uninstall_restores_everything_and_install_twice_is_one_install(self):
        net.install(TestHost(Server()))
        net.install(TestHost(Server()))
        self.assertTrue(net.installed())
        self.assertIsNot(socket.socket, REAL_SOCKET)
        net.uninstall()
        self.assertFalse(net.installed())
        self.assertIs(socket.socket, REAL_SOCKET)
        self.assertIs(socket.getaddrinfo, REAL_GETADDRINFO)
        net.uninstall()

    def test_a_refusal_is_an_error_of_the_network_kind(self):
        net.install(TestHost(Server(refuse=("blocked.test",))))
        with self.assertRaises(urllib.error.URLError) as caught:
            urllib.request.urlopen("http://blocked.test/", timeout=5)
        self.assertIsInstance(caught.exception, OSError)
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.assertNotEqual(s.connect_ex(("blocked.test", 80)), 0)
        s.close()

    def test_only_tcp_to_a_host_and_a_port(self):
        net.install(TestHost(Server()))
        with self.assertRaises(OSError):
            socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        with self.assertRaises(OSError):
            socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        with self.assertRaises(OSError):
            s.connect("/some/path")
        s.close()
        # a pair of sockets that two parts of a program use between themselves is no connection to anywhere, and still works
        a, b = socket.socketpair()
        a.sendall(b"x")
        self.assertEqual(b.recv(1), b"x")
        a.close()
        b.close()

    def test_a_name_is_never_looked_up_here(self):
        net.install(TestHost(Server()))
        self.assertEqual(socket.getaddrinfo("no-such-name.invalid", 443), [(socket.AF_INET, socket.SOCK_STREAM, 6, "", ("no-such-name.invalid", 443))])
        self.assertEqual(socket.getaddrinfo("x.test", "https")[0][4], ("x.test", 443))
        self.assertEqual(socket.getaddrinfo("x.test", None)[0][4], ("x.test", 0))
        with self.assertRaises(socket.gaierror):
            socket.getaddrinfo("x.test", "no-such-service")

    def test_options_set_before_the_connection_are_applied_to_it(self):
        net.install(TestHost(Server()))
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)   # the placeholder is a local socket: this one cannot be applied yet
        s.settimeout(3)
        s.connect(("addon.test", 80))
        self.assertEqual(s.gettimeout(), 3)
        self.assertEqual(s.getpeername(), ("addon.test", 80))
        s.close()


ADDON = """
import sys
import urllib.request
import xbmcgui
import xbmcplugin

handle = int(sys.argv[1])
try:
    with urllib.request.urlopen("http://addon.test/hello", timeout=5) as r:
        label = r.read().decode()
except OSError as e:
    label = "ERROR " + type(e).__name__
xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.nettest/", xbmcgui.ListItem(label), False)
xbmcplugin.endOfDirectory(handle)
"""

CRASH = """
import urllib.request
urllib.request.urlopen("http://addon.test/hello", timeout=5).read()
raise RuntimeError("the add-on fails after it used the network")
"""


class RunTest(unittest.TestCase):
    """The whole way: the request, the engine entry, the runner, the add-on's own code with urllib."""

    def setUp(self):
        self.files = tempfile.mkdtemp(prefix="evlc-net-test-")
        self.addCleanup(shutil.rmtree, self.files, True)
        self.before = set(sys.modules)

    def run_addon(self, source, bridge):
        folder = os.path.join(self.files, "addons", "plugin.video.nettest")
        os.makedirs(folder)
        with open(os.path.join(folder, "default.py"), "w") as f:
            f.write(source)
        a = {"name": "Net test", "version": "1.0.0", "entry": "default.py", "settings": {}, "strings": {}, "info": {}}
        request = {"url": "plugin://plugin.video.nettest/", "handle": 1, "addon": "plugin.video.nettest", "addons": {"plugin.video.nettest": a}}
        return json.loads(engine.run(json.dumps(request), self.files, bridge))

    def test_an_addon_reaches_the_web_through_evlc(self):
        server = Server(body=b"page text")
        out = self.run_addon(ADDON, FakeBridge(server))
        self.assertEqual(out["ir"]["kind"], "listing")
        self.assertEqual(out["ir"]["items"][0]["label"], "page text")
        self.assertEqual(server.opened, [("addon.test", 80)])
        self.assertIs(socket.socket, REAL_SOCKET)

    def test_a_java_exception_reaches_the_addon_as_an_oserror(self):
        class JavaException(Exception):
            """Chaquopy: a Java exception is a Python exception, but not an OSError"""

        out = self.run_addon(ADDON, FakeBridge(Server(), fail=JavaException("java.io.IOException: address not allowed")))
        self.assertTrue(out["ir"]["items"][0]["label"].startswith("ERROR URLError"), out)
        self.assertIs(socket.socket, REAL_SOCKET)

    def test_the_sockets_are_restored_when_the_addon_fails(self):
        out = self.run_addon(CRASH, FakeBridge(Server()))
        self.assertEqual(out["ir"]["kind"], "error")
        self.assertIs(socket.socket, REAL_SOCKET)
        self.assertIs(socket.getaddrinfo, REAL_GETADDRINFO)

    def test_without_a_connection_from_the_host_there_is_no_network(self):
        # the shim imported on its own (no EVLC): the host has no network, and the add-on gets an error, never a real connection
        from evlc_kodi import runner

        folder = os.path.join(self.files, "addons", "plugin.video.nettest")
        os.makedirs(folder)
        with open(os.path.join(folder, "default.py"), "w") as f:
            f.write(ADDON)
        a = {"name": "Net test", "version": "1.0.0", "path": folder, "profile": os.path.join(self.files, "p"), "entry": "default.py"}
        out = runner.run_plugin({"url": "plugin://plugin.video.nettest/", "handle": 1, "addon": "plugin.video.nettest", "addons": {"plugin.video.nettest": a}})
        self.assertTrue(out["ir"]["items"][0]["label"].startswith("ERROR"), out)


if __name__ == "__main__":
    unittest.main()
