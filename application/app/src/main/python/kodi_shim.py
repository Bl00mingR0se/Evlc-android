import json
import os
import sqlite3
import sys
import types

_DEFAULT_API_INFO = {
    "Simkl": {"client_id": "", "client_secret": "", "token": ""},
    "AniList": {"client_id": "", "client_secret": "", "token": ""},
    "Kitsu": {"client_id": "", "client_secret": "", "token": ""},
    "MyAnimeList": {"client_id": "", "client_secret": "", "token": ""},
    "Trakt": {"client_id": "", "client_secret": "", "token": ""},
}


def _load_settings(settings_json):
    if settings_json and os.path.isfile(settings_json):
        try:
            with open(settings_json, "r", encoding="utf-8") as f:
                data = json.load(f)
                if isinstance(data, dict):
                    return data
        except Exception:
            pass
    return {}


def _ensure_addon_paths(addon_dir, addons_root=None):
    candidates = [addon_dir]
    lib_dir = os.path.join(addon_dir, "resources", "lib")
    if os.path.isdir(lib_dir):
        candidates.append(lib_dir)
    if addons_root and os.path.isdir(addons_root):
        for entry in sorted(os.listdir(addons_root)):
            pkg_dir = os.path.join(addons_root, entry)
            pkg_lib = os.path.join(pkg_dir, "resources", "lib")
            if os.path.isdir(pkg_lib):
                candidates.append(pkg_lib)
    for path in reversed(candidates):
        if path and path not in sys.path:
            sys.path.insert(0, path)


def _install_kodi_modules(addon_id, addon_dir, data_dir, settings_map):
    def _make_mod(name):
        mod = sys.modules.get(name)
        if mod is None:
            mod = types.ModuleType(name)
            sys.modules[name] = mod
        return mod

    xbmc = _make_mod("xbmc")
    xbmcaddon = _make_mod("xbmcaddon")
    xbmcgui = _make_mod("xbmcgui")
    xbmcplugin = _make_mod("xbmcplugin")
    xbmcvfs = _make_mod("xbmcvfs")

    xbmc.LOGDEBUG = 0
    xbmc.LOGINFO = 1
    xbmc.LOGWARNING = 2
    xbmc.LOGERROR = 3
    xbmc.LOGFATAL = 4
    xbmc.log = lambda msg, level=1: None
    xbmc.sleep = lambda ms: None
    xbmc.getCondVisibility = lambda cond: False
    xbmc.getInfoLabel = lambda label: ""

    class Addon:
        def __init__(self, id=None):
            self.id = id or addon_id

        def getAddonInfo(self, key):
            mapping = {
                "id": self.id,
                "path": addon_dir + os.sep,
                "profile": data_dir + os.sep,
                "name": self.id,
                "version": "0.0.0",
            }
            return mapping.get(key, "")

        def getSetting(self, key):
            val = settings_map.get(key, "")
            return "" if val is None else str(val)

        def setSetting(self, key, value):
            settings_map[key] = "" if value is None else str(value)

        def getLocalizedString(self, string_id):
            return ""

    xbmcaddon.Addon = Addon
    xbmcgui.Dialog = lambda *args, **kwargs: None
    xbmcgui.DialogProgress = lambda *args, **kwargs: None
    xbmcplugin.addDirectoryItem = lambda *args, **kwargs: True
    xbmcplugin.endOfDirectory = lambda *args, **kwargs: None
    xbmcplugin.setResolvedUrl = lambda *args, **kwargs: None
    xbmcvfs.translatePath = lambda path: (
        path.replace("special://profile/", data_dir + os.sep)
        .replace("special://home/", addon_dir + os.sep)
    )


def _seed_api_info_db(data_dir):
    db_path = os.path.join(data_dir, "shim_api_info.db")
    try:
        conn = sqlite3.connect(db_path)
        conn.execute(
            "CREATE TABLE IF NOT EXISTS api_info (provider TEXT PRIMARY KEY, client_id TEXT)"
        )
        for provider, info in _DEFAULT_API_INFO.items():
            conn.execute(
                "INSERT OR IGNORE INTO api_info (provider, client_id) VALUES (?, ?)",
                (provider, info["client_id"]),
            )
        conn.commit()
        conn.close()
    except Exception:
        pass
    return db_path


def patch_database_module(db_mod, state=None):
    """Wrap database.get_info so missing providers never return None."""
    if db_mod is None:
        return
    fallbacks = state.setdefault("get_info_fallbacks", []) if isinstance(state, dict) else []
    orig_get_info = getattr(db_mod, "get_info", None)

    def safe_get_info(name, *args, **kwargs):
        result = None
        if callable(orig_get_info):
            try:
                result = orig_get_info(name, *args, **kwargs)
            except Exception:
                result = None
        if isinstance(result, dict):
            result.setdefault("client_id", "")
            return result
        fallback = dict(_DEFAULT_API_INFO.get(name, {"client_id": ""}))
        fallback.setdefault("client_id", "")
        fallbacks.append(name)
        return fallback

    db_mod.get_info = safe_get_info
    if not hasattr(db_mod, "get_show"):
        db_mod.get_show = lambda *args, **kwargs: None
    if not hasattr(db_mod, "get_unique_ids"):
        db_mod.get_unique_ids = lambda *args, **kwargs: {}


def install_shim(addon_id, addon_dir, data_dir, settings_json=None, addons_root=None):
    os.makedirs(data_dir, exist_ok=True)
    settings_map = _load_settings(settings_json)
    _ensure_addon_paths(addon_dir, addons_root=addons_root)

    state = {
        "addon_id": addon_id,
        "addon_dir": addon_dir,
        "data_dir": data_dir,
        "items": [],
        "resolved": None,
        "get_info_fallbacks": [],
    }

    _install_kodi_modules(addon_id, addon_dir, data_dir, settings_map)
    db_mod = sys.modules.get("resources.lib.ui.database")
    if db_mod is not None:
        patch_database_module(db_mod, state)

    state["db_path"] = _seed_api_info_db(data_dir)
    return state
