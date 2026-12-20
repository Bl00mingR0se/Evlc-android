# EVLC: add-on engine, the network of an add-on. The engine app has no network of its own (no INTERNET permission). While a plugin runs,
# its TCP connections are opened by EVLC: connect() asks the host (host.open_connection(name, port)); EVLC checks the address (web ports
# only, nothing on the local network), resolves the name itself and hands back a connected socket, which takes the place of the
# add-on's own socket (os.dup2). Names are never resolved here. The same trick ran on a phone in the engine test C
# (evlc_engine_spike.net_test, https included). Runs on Python 3.11 (32-bit ARM) and 3.13 (64-bit ARM).
# Known limit: ctx.wrap_socket(socket.socket()) followed by connect() on the wrapped socket does not work (the ssl module connects with the
# real socket class, which cannot reach the network: a plain error, never a connection). urllib, http.client and requests connect first and
# wrap afterwards, which works (test_net.py, TlsTest).
import errno
import os
import socket
import threading

_PORT_NAMES = {"http": 80, "https": 443}
_saved = {}

# At most this many connections are being opened at the same moment. EVLC holds one of its few Binder threads for each connection that is
# being opened (name lookup and connect take from a few ms to 10 s for a dead site); a scraper that asks 40 sites at once would hold them all
# and EVLC could not answer the system for as long as the slowest connect takes. The others wait here, on their own thread.
_OPENING = threading.BoundedSemaphore(6)
_OPEN_WAIT_SECONDS = 40


def _make_class(host, real_socket):
    class BrokeredSocket(real_socket):
        """A TCP socket whose connection comes from EVLC. Until connect() it is a placeholder (a local socket that goes nowhere)."""

        def __init__(self, family=-1, type=-1, proto=-1, fileno=None):
            if fileno is not None:
                # made from a descriptor that exists already (socketpair(), the real socket that ssl takes over): left as it is
                super().__init__(family, type, proto, fileno)
            else:
                if family not in (-1, socket.AF_INET, socket.AF_INET6):
                    raise OSError(errno.EAFNOSUPPORT, "EVLC lets an add-on open internet connections only")
                if type != -1 and (int(type) & 0xF) != socket.SOCK_STREAM:
                    raise OSError(errno.EPROTONOSUPPORT, "EVLC lets an add-on open TCP connections only")
                super().__init__(socket.AF_UNIX, socket.SOCK_STREAM, 0)
            self._peer = None
            self._options = []

        def connect(self, address):
            if not isinstance(address, tuple) or len(address) < 2:
                raise OSError(errno.EINVAL, "EVLC lets an add-on connect to a host and a port only")
            name, port = address[0], address[1]
            if not _OPENING.acquire(timeout=_OPEN_WAIT_SECONDS):
                raise socket.timeout("EVLC could not start the connection: too many are being opened at the same time")
            try:
                fd = host.open_connection(str(name), int(port))
            finally:
                _OPENING.release()
            timeout = self.gettimeout()
            os.dup2(fd, self.fileno())
            os.close(fd)
            self.settimeout(timeout)
            self._peer = (name, port)
            # the options that were set before (TCP_NODELAY, keep-alive) could not be applied to the placeholder: now they can
            for args in self._options:
                try:
                    super().setsockopt(*args)
                except OSError:
                    pass

        def connect_ex(self, address):
            try:
                self.connect(address)
            except OSError as e:
                return e.errno or errno.ECONNREFUSED
            return 0

        def setsockopt(self, *args):
            self._options.append(args)
            try:
                super().setsockopt(*args)
            except OSError:
                pass

        def getpeername(self):
            return self._peer or ("0.0.0.0", 0)

    return BrokeredSocket


def _getaddrinfo(name, port, family=0, type=0, proto=0, flags=0):
    """No name lookup in the engine (it could not do one): the name goes to EVLC with the connection, and EVLC resolves it."""
    if isinstance(name, (bytes, bytearray)):
        name = bytes(name).decode("ascii", "replace")
    if port is None or port == "":
        number = 0
    elif isinstance(port, str) and not port.isdigit():
        if port not in _PORT_NAMES:
            raise socket.gaierror(socket.EAI_SERVICE, "the service is not known")
        number = _PORT_NAMES[port]
    else:
        number = int(port)
    return [(socket.AF_INET, socket.SOCK_STREAM, 6, "", (name, number))]


def install(host):
    """From now on the sockets of Python are opened by [host] (see evlc_kodi.core.Host.open_connection). Nothing happens when it is installed already."""
    if _saved:
        return
    _saved["socket"] = socket.socket
    _saved["getaddrinfo"] = socket.getaddrinfo
    socket.socket = _make_class(host, socket.socket)
    socket.getaddrinfo = _getaddrinfo


def uninstall():
    """The sockets of Python are the ones it started with again."""
    if not _saved:
        return
    socket.socket = _saved["socket"]
    socket.getaddrinfo = _saved["getaddrinfo"]
    _saved.clear()


def installed():
    return bool(_saved)
