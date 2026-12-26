# EVLC: add-on engine, Kodi shim: runs one call of a plugin add-on (a plugin:// address) and returns plain data.
# The app (Kotlin) has read addon.xml, settings.xml and the language files; it hands over what the run needs as plain data (see
# run_plugin). Python only runs the dynamic part of the add-on: default.py, with the Kodi modules of this shim in place of Kodi's.
import builtins
import xml.etree.ElementTree as ET
import json
import os
import sqlite3
import sys
import time
import traceback
import types
from urllib.parse import quote, unquote, urlparse

from evlc_kodi import core, net, windows

_SQLITE_ATTACH = getattr(sqlite3, "SQLITE_ATTACH", 24)
_SQLITE_DETACH = getattr(sqlite3, "SQLITE_DETACH", 25)
_SQLITE_FUNCTION = getattr(sqlite3, "SQLITE_FUNCTION", 31)
_SQLITE_PRAGMA = getattr(sqlite3, "SQLITE_PRAGMA", 19)
_SQLITE_IGNORE = getattr(sqlite3, "SQLITE_IGNORE", 2)
# EVLC: the PRAGMAs that change the file itself or how it is kept (journal, locking, header numbers, checkpoints). An add-on written for Kodi runs
# them on every database it opens (Otaku: journal_mode = WAL, on info.db of its context add-on). On a database that the jail opens read-only they
# do nothing, instead of ending the add-on with "attempt to write a readonly database".
_RO_IGNORED_PRAGMAS = frozenset({"journal_mode", "locking_mode", "user_version", "application_id", "auto_vacuum", "page_size",
                                 "wal_checkpoint", "incremental_vacuum"})
_ORIG_SQLITE_CONNECT = sqlite3.connect
_ORIG_DBAPI2_CONNECT = sqlite3.dbapi2.connect


def _inside(path, root_real):
    real = os.path.realpath(path)
    return real == root_real or real.startswith(root_real + os.sep)


def _extract_db_path(database, is_uri):
    raw = os.fspath(database)
    if isinstance(raw, bytes):
        raw = raw.decode("utf-8", "surrogateescape")
    if raw == ":memory:" or raw == "":
        return raw, True
    if is_uri or raw.startswith("file:"):
        parsed = urlparse(raw)
        return unquote(parsed.path), False
    return raw, False


def _ro_uri(real_path):
    """EVLC: the address under which the files of an add-on are opened: read-only and immutable. Nothing is written next to the file (no -wal and
    -shm files), no lock is taken, and the folder need not be writable. The path is percent-encoded: a name with a space, '#', '?' or '%' in it
    would otherwise open another file (or none) without an error that says so."""
    return "file:" + quote(real_path, safe="/") + "?mode=ro&immutable=1"


def _install_sqlite_jail(main, ctx):
    """Jails sqlite3 strictly to this add-on's own profile (RW) and its/dependency addon folders (RO)."""
    profile_real = os.path.realpath(main["profile"]) if main.get("profile") else ""
    addon_roots = [
        os.path.realpath(a["path"])
        for a in ctx.addons.values()
        if a.get("path")
    ]
    if main.get("path"):
        main_real = os.path.realpath(main["path"])
        if main_real not in addon_roots:
            addon_roots.append(main_real)

    seen = set()   # EVLC: each database is named once in the log of a run

    def _make_authorizer(read_only):
        def _authorizer(action, arg1, arg2, dbname, source):
            if action in (_SQLITE_ATTACH, _SQLITE_DETACH):
                ctx.log(3, "EVLC SQLite jail blocked ATTACH/DETACH")
                return sqlite3.SQLITE_DENY
            if action == _SQLITE_FUNCTION and isinstance(arg2, str) and arg2.lower() == "load_extension":
                ctx.log(3, "EVLC SQLite jail blocked load_extension()")
                return sqlite3.SQLITE_DENY
            if read_only and action == _SQLITE_PRAGMA and arg2 is not None and isinstance(arg1, str) and arg1.lower() in _RO_IGNORED_PRAGMAS:
                return _SQLITE_IGNORE   # EVLC: the PRAGMA is skipped, not refused (see _RO_IGNORED_PRAGMAS)
            return sqlite3.SQLITE_OK
        return _authorizer

    def _jailed_connect(database, *args, **kwargs):
        is_uri = bool(kwargs.get("uri", False))
        path, is_mem = _extract_db_path(database, is_uri)
        read_only = False
        if not is_mem:
            in_profile = bool(profile_real) and _inside(path, profile_real)
            in_addon = any(_inside(path, r) for r in addon_roots)
            if not (in_profile or in_addon):
                ctx.log(3, "EVLC SQLite jail blocked DB outside sandbox: " + _short(path, ctx))
                raise PermissionError("SQLite database path is outside the add-on sandbox")
            real = os.path.realpath(path)
            if in_addon and not in_profile:
                # EVLC: a database in the folder of an add-on is read-only, also when the add-on asks for a URI with another mode
                if not os.path.isfile(real):
                    ctx.log(3, "EVLC SQLite jail: there is no database file " + _short(real, ctx) + " (files of the add-on missing? import the add-on again)")
                database = _ro_uri(real)
                kwargs["uri"] = True
                read_only = True
            if real not in seen:
                seen.add(real)
                ctx.log(1, "EVLC SQLite " + ("read-only " if read_only else "") + _short(real, ctx) +
                        (" (%d bytes)" % os.path.getsize(real) if os.path.isfile(real) else " (new file)"))
        conn = _ORIG_SQLITE_CONNECT(database, *args, **kwargs)
        try:
            if hasattr(conn, "enable_load_extension"):
                conn.enable_load_extension(False)
        except Exception:
            pass
        conn.set_authorizer(_make_authorizer(read_only))
        return conn
        
    sqlite3.connect = _jailed_connect
    sqlite3.dbapi2.connect = _jailed_connect

def _uninstall_sqlite_jail():
    sqlite3.connect = _ORIG_SQLITE_CONNECT
    sqlite3.dbapi2.connect = _ORIG_DBAPI2_CONNECT
    

def split_plugin_url(url):
    """plugin://id/path?query  ->  ("plugin://id/path", "?query") as Kodi hands them to the add-on in sys.argv[0] and sys.argv[2]."""
    base, q, query = core.text_of(url).partition("?")
    return base, ("?" + query if q else "")


# EVLC: the folder of the engine's own Python files (the shim); its path is nothing the person or the add-on author needs to see
_ENGINE_DIR = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _short(text, ctx):
    text = text.replace(_ENGINE_DIR, "<evlc>")
    for aid, a in ctx.addons.items():
        for key in ("path", "profile"):
            p = a.get(key)
            if p:
                text = text.replace(p, "<" + aid + (":data>" if key == "profile" else ">"))
    for key in ("home", "temp"):
        p = ctx.roots.get(key)
        if p:
            text = text.replace(p, "<" + key + ">")
    return text


def _purge(before, roots):
    """The modules that the add-on loaded are forgotten, so that the next run starts from its files again and nothing is shared."""
    for name in list(sys.modules):
        if name in before:
            continue
        m = sys.modules.get(name)
        places = [getattr(m, "__file__", None) or ""] + list(getattr(m, "__path__", []) or [])
        if any(p.startswith(r + os.sep) or p == r for p in places for r in roots):
            del sys.modules[name]
def _log_profile_files(ctx, profile_dir):
    """EVLC: what the profile of an add-on holds after its startup service ran: a database that the service was to download is there, or it is not."""
    try:
        names = sorted(n for n in os.listdir(profile_dir) if n.endswith((".db", ".tmp", ".json")))
        listing = ", ".join("%s %d bytes" % (n, os.path.getsize(os.path.join(profile_dir, n))) for n in names[:12])
        ctx.log(1, "EVLC profile after the startup service: " + (listing or "no database or json file"))
    except OSError:
        pass


def _run_startup_services(main, ctx):
    """Runs any <extension point='xbmc.service'> once per add-on version so DBs/tables initialize cleanly."""
    addon_dir = main.get("path") or ""
    profile_dir = main.get("profile") or ""
    if not addon_dir or not profile_dir:
        return
    version = str(main.get("version") or "0.0.0")
    marker = os.path.join(profile_dir, ".evlc_service_ver2")
    try:
        if os.path.isfile(marker) and open(marker, "r", encoding="utf-8").read().strip() == version:
            ctx.log(1, "EVLC startup service: ran before for version " + version)
            return
    except OSError:
        pass
    xml_path = os.path.join(addon_dir, "addon.xml")
    if not os.path.isfile(xml_path):
        return
    try:
        raw = open(xml_path, "rb").read(200_000)
        low = raw.lower()
        if b"<!doctype" in low or b"<!entity" in low:
            return
        root = ET.fromstring(raw)
    except Exception:
        return
    addon_real = os.path.realpath(addon_dir)
    saved_aborted = ctx.aborted
    ctx.aborted = True  # Make Monitor.abortRequested() return True so background loops exit after startup
    ok = True
    try:
        for ext in root.findall("./extension"):
            if ext.attrib.get("point") != "xbmc.service":
                continue
            lib = ext.attrib.get("library") or ""
            if not lib:
                continue
            svc_path = os.path.realpath(os.path.join(addon_dir, lib))
            if not svc_path.startswith(addon_real + os.sep) or not os.path.isfile(svc_path):
                continue
            try:
                with open(svc_path, "rb") as f:
                    svc_code = compile(f.read(), svc_path, "exec")
                svc_mod = types.ModuleType("__main__")
                svc_mod.__file__ = svc_path
                svc_mod.__builtins__ = builtins
                started = time.monotonic()
                exec(svc_code, svc_mod.__dict__)
                ctx.log(1, "EVLC ran startup service: %s (%.1f s)" % (lib, time.monotonic() - started))
            except SystemExit:
                pass
            except Exception as e:
                ok = False
                where = ""
                try:
                    frame = traceback.extract_tb(e.__traceback__)[-1]
                    where = " at " + _short(frame.filename, ctx) + ":" + str(frame.lineno)
                except Exception:
                    pass
                ctx.log(3, "EVLC startup service error (" + lib + "): " + type(e).__name__ + ": " + str(e)[:200] + where)
    finally:
        ctx.aborted = saved_aborted
        _log_profile_files(ctx, profile_dir)
    if ok:
        try:
            with open(marker, "w", encoding="utf-8") as f:
                f.write(version)
        except OSError:
            pass
def run_plugin(request, host=None):
    """request: {"url": "plugin://id/path?query", "handle": 1, "resume": false, "addon": "id", "roots": {"home", "temp"},
    "addons": {id: {"name", "version", "path", "profile", "entry", "library", "settings", {}, "strings", {}, "info", {}}}}
    Returns {"ir": the IR message (listing, resolve or error), "log": [[level, text], ...]}."""
    ctx = core.Context(host or core.NullHost(), request)
    saved = (list(sys.path), list(sys.argv), sys.modules.get("__main__"), set(sys.modules))
    roots = [os.path.realpath(a["path"]) for a in ctx.addons.values() if a.get("path")]
    core.set_current(ctx)
    try:
        main = ctx.addons.get(ctx.main_id)
        if not main or not main.get("path"):
            raise core.UnsupportedFeature("an add-on that is not installed (" + ctx.main_id[:60] + ")")
        base, query = split_plugin_url(request.get("url"))
        sys.argv = [base, str(ctx.handle), query, "resume:true" if request.get("resume") else "resume:false"]
        paths = [main["path"]]
        for aid, a in ctx.addons.items():
            lib = a.get("library")
            if aid != ctx.main_id and lib is not None and a.get("path"):
                paths.append(os.path.join(a["path"], lib) if lib else a["path"])
        sys.path[:0] = paths
        # EVLC: the sockets of the add-on are opened by EVLC for as long as it runs (see evlc_kodi.net)
        net.install(ctx.host)
        _install_sqlite_jail(main, ctx)
        _run_startup_services(main, ctx)
        entry = os.path.join(main["path"], main.get("entry") or "default.py")
        with open(entry, "rb") as f:
            code = compile(f.read(), entry, "exec")
        module = types.ModuleType("__main__")
        module.__file__ = entry
        module.__builtins__ = builtins
        sys.modules["__main__"] = module
        exec(code, module.__dict__)
    except SystemExit:
        pass
    except core.UnsupportedFeature as e:
        ctx.error = ("This add-on needs something that EVLC does not have yet: " + str(e) + ".", "")
    except BaseException as e:
        # EVLC: the first frame is this runner's own exec() call: left out, the trace starts with the add-on
        first = e.__traceback__.tb_next if e.__traceback__ is not None else None
        trace = "".join(traceback.format_exception(type(e), e, first, limit=-12))
        ctx.error = ("The add-on stopped because of an error (" + type(e).__name__ + ").", _short(trace, ctx))
        ctx.log(3, "add-on error: " + type(e).__name__ + ": " + str(e)[:300])
    finally:
        windows.close_all(ctx)   # EVLC: the app shows the windows of the add-on; the ones it left open are closed
        ctx.aborted = True
        _uninstall_sqlite_jail()
        net.uninstall()
        sys.path[:] = saved[0]
        sys.argv = saved[1]
        if saved[2] is not None:
            sys.modules["__main__"] = saved[2]
        else:
            sys.modules.pop("__main__", None)
        _purge(saved[3], roots)
        core.set_current(None)
    return {"ir": ctx.message(), "log": ctx.logs}


def dump_result(result):
    """The text the Java side hands to the app: UTF-8 JSON. Should something with a broken character have got through, plain ASCII with
    escapes always goes over (the app's reader decides what to do with it)."""
    text = json.dumps(result, ensure_ascii=False, separators=(",", ":"))
    try:
        text.encode("utf-8")
    except UnicodeEncodeError:
        text = json.dumps(result, ensure_ascii=True, separators=(",", ":"))
    return text


def run_plugin_json(request_json, host=None):
    """The same with JSON text in and out."""
    try:
        request = json.loads(request_json)
    except ValueError as e:
        return json.dumps({"ir": core.error_message("The request to the engine was not valid.", str(e)), "log": []})
    return dump_result(run_plugin(request, host))
