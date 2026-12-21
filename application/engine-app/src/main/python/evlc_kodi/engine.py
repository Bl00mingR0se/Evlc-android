# EVLC: add-on engine, the entry that the Java side of the engine app calls (EngineService.runAddon), and the Java side of the doorway to
# EVLC. EVLC (the main app) sends the request: the address to run, the add-ons with their names, versions, settings and strings. Where
# the files of the add-ons are is the engine's own business: they live in the engine app's folder, never in a path that EVLC names.
import json
import os
import re
import sys

from evlc_kodi import core, runner

_ADDON_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")


class JavaHost(core.Host):
    """EVLC as an add-on sees it from inside the engine: a question to the person, a setting to keep, a progress bar. The call goes to the
    Java side (EngineBridge.hostCall), which sends it to EVLC and waits for the answer. Plain text in, plain text out."""

    def __init__(self, bridge):
        self._bridge = bridge

    def call(self, op, args):
        text = self._bridge.hostCall(op, json.dumps(args, ensure_ascii=False, separators=(",", ":")))
        if not text:
            return None
        try:
            return json.loads(text)
        except ValueError:
            return None

    def open_connection(self, host, port):
        """EVLC (EngineBridge.openConnection) opens the connection under its policy and gives the descriptor of the connected socket. A Java
        exception (the address is not allowed, no answer from the name server...) becomes the error that Python code expects."""
        try:
            return int(self._bridge.openConnection(host, port))
        except OSError:
            raise
        except Exception as e:
            raise ConnectionRefusedError("EVLC did not open the connection to " + host + ":" + str(port) + " (" + str(e)[:150] + ")")


def complete(request, files_root):
    """Adds what only the engine knows: the folders of the add-ons. An id that is not a plain add-on id is refused (no '/', no '..')."""
    addons = request.get("addons")
    if not isinstance(addons, dict) or not addons:
        raise ValueError("the request names no add-on")
    for aid, a in addons.items():
        if not isinstance(aid, str) or not _ADDON_ID.match(aid) or ".." in aid:
            raise ValueError("not an add-on id: " + str(aid)[:40])
        if not isinstance(a, dict):
            raise ValueError("the description of " + aid + " is not an object")
        a["path"] = os.path.join(files_root, "addons", aid)
        a["profile"] = os.path.join(files_root, "userdata", aid)
        os.makedirs(a["profile"], exist_ok=True)
    request["roots"] = {"home": os.path.join(files_root, "home"), "temp": os.path.join(files_root, "temp")}
    for folder in request["roots"].values():
        os.makedirs(folder, exist_ok=True)
    addons_real = os.path.realpath(os.path.join(files_root, "addons"))
    dep_paths = request.get("dep_lib_paths")
    if isinstance(dep_paths, list):
        for p in reversed(dep_paths):
            if not isinstance(p, str):
                continue
            real_p = os.path.realpath(p)
            if real_p.startswith(addons_real + os.sep) and os.path.isdir(real_p):
                if real_p not in sys.path:
                    sys.path.insert(0, real_p)


def run(request_json, files_root, bridge=None):
    """One call of a plugin add-on. Returns the JSON text {"ir": ..., "log": [...]}; it never raises."""
    try:
        request = json.loads(request_json)
        if not isinstance(request, dict):
            raise ValueError("the request is not an object")
        complete(request, files_root)
        if bridge is None:
            from java import jclass  # Chaquopy: only this module uses it, never an add-on

            bridge = jclass("io.github.bl00mingr0se.evlc.engine.EngineBridge")
        result = runner.run_plugin(request, JavaHost(bridge))
    except Exception as e:  # the runner reports the errors of an add-on itself; this is a request that is not as expected
        result = {"ir": core.error_message("The request to the engine was not valid.", type(e).__name__ + ": " + str(e)[:200]), "log": []}
    return runner.dump_result(result)
