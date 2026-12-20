# EVLC: add-on engine, Kodi shim: runs one call of a plugin add-on (a plugin:// address) and returns plain data.
# The app (Kotlin) has read addon.xml, settings.xml and the language files; it hands over what the run needs as plain data (see
# run_plugin). Python only runs the dynamic part of the add-on: default.py, with the Kodi modules of this shim in place of Kodi's.
import builtins
import importlib.util
import json
import os
import sys
import traceback
import types

from evlc_kodi import core, net, windows

_DATABASE_MODULE_NAME = "resources.lib.ui.database"
_SHIM_ATTR = "_evlc_get_info_patched"


def _normalize_api_info(info):
    if isinstance(info, dict):
        if "client_id" not in info:
            patched = dict(info)
            patched["client_id"] = ""
            return patched
        return info
    return {"client_id": ""}


def _patch_database_module(mod):
    if mod is None or getattr(mod, _SHIM_ATTR, False):
        return
    orig_get_info = getattr(mod, "get_info", None)
    if not callable(orig_get_info):
        return

    def _safe_get_info(*args, **kwargs):
        try:
            res = orig_get_info(*args, **kwargs)
        except Exception:
            res = None
        return _normalize_api_info(res)

    setattr(_safe_get_info, _SHIM_ATTR, True)
    mod.get_info = _safe_get_info
    setattr(mod, _SHIM_ATTR, True)


class _DatabasePatchFinder:
    """Wraps resources.lib.ui.database the first time it finishes importing."""

    def find_spec(self, fullname, path, target=None):
        if fullname != _DATABASE_MODULE_NAME:
            return None
        try:
            sys.meta_path.remove(self)
        except ValueError:
            return None
        try:
            spec = importlib.util.find_spec(fullname)
            if spec is None or spec.loader is None:
                return None
            orig_exec = spec.loader.exec_module

            def _exec_and_patch(module):
                orig_exec(module)
                _patch_database_module(module)

            spec.loader.exec_module = _exec_and_patch
            return spec
        finally:
            if self not in sys.meta_path:
                sys.meta_path.insert(0, self)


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


def run_plugin(request, host=None):
    """request: {"url": "plugin://id/path?query", "handle": 1, "resume": false, "addon": "id", "roots": {"home", "temp"},
    "addons": {id: {"name", "version", "path", "profile", "entry", "library", "settings", {}, "strings", {}, "info", {}}}}
    Returns {"ir": the IR message (listing, resolve or error), "log": [[level, text], ...]}."""
    ctx = core.Context(host or core.NullHost(), request)
    saved = (list(sys.path), list(sys.argv), sys.modules.get("__main__"), set(sys.modules))
    roots = [os.path.realpath(a["path"]) for a in ctx.addons.values() if a.get("path")]
    db_finder = _DatabasePatchFinder()
    sys.meta_path.insert(0, db_finder)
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
        _patch_database_module(sys.modules.get(_DATABASE_MODULE_NAME))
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
        net.uninstall()
        try:
            sys.meta_path.remove(db_finder)
        except ValueError:
            pass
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
