import json
import os
import sys
import types


class _VideoInfoTagStub:
    def setTitle(self, value):
        pass

    def setTvShowTitle(self, value):
        pass

    def setSeason(self, value):
        pass

    def setEpisode(self, value):
        pass

    def setPlot(self, value):
        pass

    def setYear(self, value):
        pass

    def setRating(self, value, votes=0):
        pass

    def setMediaType(self, value):
        pass


class _VfsFileStub:
    def __init__(self, path, mode="r"):
        self.path = path
        self.mode = mode
        self._fp = None
        if "r" in mode and "w" not in mode and "+" not in mode:
            if os.path.isfile(path):
                self._fp = open(path, "rb" if "b" in mode else "r", encoding=None if "b" in mode else "utf-8")
        else:
            parent = os.path.dirname(path)
            if parent:
                os.makedirs(parent, exist_ok=True)
            open_mode = "wb" if "b" in mode and "w" in mode else ("w" if "w" in mode else ("a+b" if "b" in mode else "a+"))
            self._fp = open(path, open_mode, encoding=None if "b" in open_mode else "utf-8")

    def read(self, size=-1):
        if self._fp is None:
            return b"" if "b" in self.mode else ""
        return self._fp.read(size)

    def write(self, data):
        if self._fp is None:
            return 0
        return self._fp.write(data)

    def size(self):
        if os.path.isfile(self.path):
            return os.path.getsize(self.path)
        return 0

    def close(self):
        if self._fp is not None:
            try:
                self._fp.close()
            finally:
                self._fp = None

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_val, exc_tb):
        self.close()
        return False


def install_shim(addon_id, addon_dir, data_dir, settings_json=None, addons_root=None):
    settings = {}
    if settings_json and os.path.isfile(settings_json):
        with open(settings_json, "r", encoding="utf-8") as f:
            loaded = json.load(f)
            if isinstance(loaded, dict):
                settings = loaded

    addon_root_clean = os.path.abspath(addon_dir)
    data_root_clean = os.path.abspath(data_dir)
    os.makedirs(data_root_clean, exist_ok=True)

    def translate_path(path):
        if not path:
            return ""
        s = str(path)
        if s.startswith("special://profile/"):
            return os.path.join(data_root_clean, s[len("special://profile/"):].lstrip("/\\"))
        if s.startswith("special://home/"):
            base = os.path.abspath(addons_root) if addons_root else os.path.dirname(addon_root_clean)
            return os.path.join(base, s[len("special://home/"):].lstrip("/\\"))
        if s.startswith("special://temp/"):
            temp_dir = os.path.join(data_root_clean, "temp")
            os.makedirs(temp_dir, exist_ok=True)
            return os.path.join(temp_dir, s[len("special://temp/"):].lstrip("/\\"))
        return s

    # --- xbmc ---
    xbmc = types.ModuleType("xbmc")
    xbmc.LOGDEBUG = 0
    xbmc.LOGINFO = 1
    xbmc.LOGWARNING = 2
    xbmc.LOGERROR = 3
    xbmc.LOGFATAL = 4
    xbmc.log = lambda msg, level=1: print(f"[kodi:{level}] {msg}")
    xbmc.getCondVisibility = lambda _cond: False
    xbmc.getInfoLabel = lambda _label: ""
    xbmc.getLanguage = lambda *args, **kwargs: "English"
    xbmc.getIPAddress = lambda: "127.0.0.1"
    xbmc.executebuiltin = lambda _cmd, wait=False: None
    xbmc.sleep = lambda ms: None
    xbmc.translatePath = translate_path
    xbmc.validatePath = translate_path
    xbmc.makeLegalFilename = lambda filename: "".join(
        c if c not in '<>:"/\\|?*' else "_" for c in str(filename)
    )

    class Monitor:
        def __init__(self):
            pass

        def waitForAbort(self, timeout=0.0):
            return False

        def abortRequested(self):
            return False

        def onSettingsChanged(self):
            pass

    class Player:
        def __init__(self):
            pass

        def isPlaying(self):
            return False

        def isPlayingVideo(self):
            return False

        def getPlayingFile(self):
            return ""

        def stop(self):
            pass

    xbmc.Monitor = Monitor
    xbmc.Player = Player

     # --- xbmcaddon ---
    xbmcaddon = types.ModuleType("xbmcaddon")

    class Addon:
        def __init__(self, id=None):
            self.id = id or addon_id

        def getSetting(self, key):
            val = settings.get(key, "")
            return "" if val is None else str(val)

        def getSettingBool(self, key):
            val = settings.get(key, False)
            if isinstance(val, bool):
                return val
            return str(val).strip().lower() in ("1", "true", "yes", "on")

        def getSettingInt(self, key):
            try:
                return int(settings.get(key, 0))
            except (TypeError, ValueError):
                return 0

        def getSettingNumber(self, key):
            try:
                return float(settings.get(key, 0.0))
            except (TypeError, ValueError):
                return 0.0

        def setSetting(self, key, value):
            settings[key] = value

        def setSettingBool(self, key, value):
            settings[key] = bool(value)

        def setSettingInt(self, key, value):
            settings[key] = int(value)

        def setSettingNumber(self, key, value):
            settings[key] = float(value)

        def getLocalizedString(self, string_id):
            return ""

        def openSettings(self):
            pass

        def getAddonInfo(self, key):
            resolved_dir = addon_root_clean
            resolved_profile = data_root_clean
            if self.id != addon_id and addons_root:
                candidate = os.path.join(addons_root, self.id)
                if os.path.isdir(candidate):
                    resolved_dir = os.path.abspath(candidate)
                resolved_profile = os.path.abspath(os.path.join(os.path.dirname(addons_root), "data", self.id))
            info = {
                "id": self.id,
                "path": resolved_dir,
                "profile": resolved_profile,
                "name": self.id,
                "version": "0.0.0",
                "type": "xbmc.python.pluginsource",
            }
            return info.get(key, "")

    xbmcaddon.Addon = Addon

    # --- xbmcvfs ---
    xbmcvfs = types.ModuleType("xbmcvfs")
    xbmcvfs.translatePath = translate_path
    xbmcvfs.exists = lambda p: os.path.exists(translate_path(p))
    xbmcvfs.mkdir = lambda p: os.makedirs(translate_path(p), exist_ok=True)
    xbmcvfs.mkdirs = lambda p: os.makedirs(translate_path(p), exist_ok=True)
    xbmcvfs.rmdir = lambda p: os.rmdir(translate_path(p)) if os.path.isdir(translate_path(p)) else False
    xbmcvfs.delete = lambda p: os.remove(translate_path(p)) if os.path.isfile(translate_path(p)) else False
    xbmcvfs.listdir = lambda p: ([], []) if not os.path.isdir(translate_path(p)) else (
        [d for d in os.listdir(translate_path(p)) if os.path.isdir(os.path.join(translate_path(p), d))],
        [f for f in os.listdir(translate_path(p)) if os.path.isfile(os.path.join(translate_path(p), f))],
    )

    def open_vfs_file(path, mode="r"):
        return _VfsFileStub(translate_path(path), mode)

    xbmcvfs.File = open_vfs_file

# --- xbmcgui ---
    xbmcgui = types.ModuleType("xbmcgui")
    xbmcgui.ICON_NONE = 0
    xbmcgui.ICON_INFO = 1
    xbmcgui.ICON_WARNING = 2
    xbmcgui.ICON_ERROR = 3

    class ListItem:
        def __init__(self, label="", path="", offscreen=False):
            self.label = label
            self.path = path
            self.offscreen = offscreen
            self.info = {}
            self.properties = {}
            self.art = {}
            self.context_menu = []
            self._tag = _VideoInfoTagStub()

        def setLabel(self, label):
            self.label = label

        def setPath(self, path):
            self.path = path

        def getPath(self):
            return self.path

        def setInfo(self, _type, info_labels):
            if isinstance(info_labels, dict):
                self.info.update(info_labels)

        def setArt(self, art_dict):
            if isinstance(art_dict, dict):
                self.art.update(art_dict)

        def setProperty(self, key, value):
            self.properties[key] = value

        def getProperty(self, key):
            return self.properties.get(key, "")

        def addContextMenuItems(self, items, replaceItems=False):
            if replaceItems:
                self.context_menu = list(items or [])
            else:
                self.context_menu.extend(items or [])

        def addStreamInfo(self, stream_type, values):
            pass

        def setContentLookup(self, enable):
            pass

        def getVideoInfoTag(self):
            return self._tag

    class Dialog:
        def notification(self, heading, message, icon=0, time=5000, sound=True):
            print(f"[notify] {heading}: {message}")

        def ok(self, heading, message):
            return True

        def yesno(self, heading, message, *args, **kwargs):
            return False

        def select(self, heading, items, *args, **kwargs):
            return -1

        def multiselect(self, heading, options, *args, **kwargs):
            return None

        def input(self, heading, defaultt="", *args, **kwargs):
            return defaultt

        def browse(self, *args, **kwargs):
            return ""

    class DialogProgress:
        def create(self, heading, message=""):
            pass

        def update(self, percent, message=""):
            pass

        def iscanceled(self):
            return False

        def close(self):
            pass

    xbmcgui.ListItem = ListItem
    xbmcgui.Dialog = Dialog
    xbmcgui.DialogProgress = DialogProgress

# --- xbmcplugin ---
    collected_items = []
    resolved_url = {"url": None, "ok": False, "properties": {}}
    plugin_meta = {"content": None, "category": None, "sort_methods": []}

    xbmcplugin = types.ModuleType("xbmcplugin")
    xbmcplugin.SORT_METHOD_NONE = 0
    xbmcplugin.SORT_METHOD_LABEL = 1
    xbmcplugin.SORT_METHOD_DATE = 2
    xbmcplugin.SORT_METHOD_TITLE = 3

    def add_directory_item(_handle, url, listitem, isFolder=False, totalItems=0):
        collected_items.append({
            "url": url,
            "label": getattr(listitem, "label", ""),
            "isFolder": bool(isFolder),
            "properties": dict(getattr(listitem, "properties", {})),
            "art": dict(getattr(listitem, "art", {})),
        })
        return True

    def add_directory_items(_handle, items, totalItems=0):
        for entry in items or []:
            if len(entry) >= 3:
                url, listitem, is_folder = entry[0], entry[1], entry[2]
                add_directory_item(_handle, url, listitem, isFolder=is_folder)
        return True

    def set_resolved_url(_handle, succeeded, listitem):
        resolved_url["ok"] = bool(succeeded)
        resolved_url["url"] = getattr(listitem, "path", None)
        resolved_url["properties"] = dict(getattr(listitem, "properties", {}))

    xbmcplugin.addDirectoryItem = add_directory_item
    xbmcplugin.addDirectoryItems = add_directory_items
    xbmcplugin.endOfDirectory = lambda *args, **kwargs: None
    xbmcplugin.setResolvedUrl = set_resolved_url
    xbmcplugin.setContent = lambda _handle, content: plugin_meta.__setitem__("content", content)
    xbmcplugin.setPluginCategory = lambda _handle, category: plugin_meta.__setitem__("category", category)
    xbmcplugin.setPluginFanart = lambda _handle, image="", color1="", color2="", color3="": None
    xbmcplugin.addSortMethod = lambda _handle, sortMethod, *args, **kwargs: plugin_meta["sort_methods"].append(sortMethod)

    for name, mod in (
        ("xbmc", xbmc),
        ("xbmcaddon", xbmcaddon),
        ("xbmcgui", xbmcgui),
        ("xbmcplugin", xbmcplugin),
        ("xbmcvfs", xbmcvfs),
    ):
        sys.modules[name] = mod

    candidate_paths = [
        addon_root_clean,
        os.path.join(addon_root_clean, "resources", "lib"),
    ]
    if addons_root and os.path.isdir(addons_root):
        try:
            for entry_name in sorted(os.listdir(addons_root)):
                dep_dir = os.path.join(addons_root, entry_name)
                if not os.path.isdir(dep_dir):
                    continue
                candidate_paths.append(dep_dir)
                dep_lib = os.path.join(dep_dir, "resources", "lib")
                if os.path.isdir(dep_lib):
                    candidate_paths.append(dep_lib)
                dep_lib_alt = os.path.join(dep_dir, "lib")
                if os.path.isdir(dep_lib_alt):
                    candidate_paths.append(dep_lib_alt)
        except OSError:
            pass

    for p in candidate_paths:
        if os.path.isdir(p) and p not in sys.path:
            sys.path.insert(0, p)

    return {
        "items": collected_items,
        "resolved": resolved_url,
        "meta": plugin_meta,
    }
