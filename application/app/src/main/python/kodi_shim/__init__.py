import json
import os
import sys
import types


def install_shim(addon_id, addon_dir, data_dir, settings_json=None):
    settings = {}
    if settings_json and os.path.isfile(settings_json):
        with open(settings_json, "r", encoding="utf-8") as f:
            settings = json.load(f) or {}

    xbmc = types.ModuleType("xbmc")
    xbmc.LOGDEBUG = 0
    xbmc.LOGINFO = 1
    xbmc.LOGWARNING = 2
    xbmc.LOGERROR = 3
    xbmc.log = lambda msg, level=1: print(f"[kodi:{level}] {msg}")
    xbmc.getCondVisibility = lambda _cond: False
    xbmc.executebuiltin = lambda _cmd: None
    xbmc.sleep = lambda ms: None

    def translate_path(path):
        if path.startswith("special://profile/"):
            return os.path.join(data_dir, path[len("special://profile/"):])
        if path.startswith("special://home/"):
            return os.path.join(addon_dir, "..", path[len("special://home/"):])
        return path

    xbmc.translatePath = translate_path

    class Monitor:
        def waitForAbort(self, timeout=0.0):
            return False

        def abortRequested(self):
            return False

    class Player:
        def isPlaying(self):
            return False

    xbmc.Monitor = Monitor
    xbmc.Player = Player

    xbmcaddon = types.ModuleType("xbmcaddon")

    class Addon:
        def __init__(self, id=None):
            self.id = id or addon_id

        def getSetting(self, key):
            val = settings.get(key, "")
            return "" if val is None else str(val)

        def setSetting(self, key, value):
            settings[key] = value

        def getAddonInfo(self, key):
            info = {
                "id": self.id,
                "path": addon_dir,
                "profile": data_dir,
                "name": self.id,
                "version": "0.0.0",
            }
            return info.get(key, "")

    xbmcaddon.Addon = Addon

    xbmcvfs = types.ModuleType("xbmcvfs")
    xbmcvfs.translatePath = translate_path
    xbmcvfs.exists = lambda p: os.path.exists(translate_path(p))
    xbmcvfs.mkdirs = lambda p: os.makedirs(translate_path(p), exist_ok=True)

    xbmcgui = types.ModuleType("xbmcgui")

    class ListItem:
        def __init__(self, label="", path=""):
            self.label = label
            self.path = path
            self.info = {}
            self.properties = {}

        def setInfo(self, _type, info_labels):
            self.info.update(info_labels or {})

        def setProperty(self, key, value):
            self.properties[key] = value

    class Dialog:
        def notification(self, heading, message, *args, **kwargs):
            print(f"[notify] {heading}: {message}")

        def ok(self, heading, message):
            return True

    xbmcgui.ListItem = ListItem
    xbmcgui.Dialog = Dialog

    collected_items = []
    resolved_url = {"url": None, "ok": False}

    xbmcplugin = types.ModuleType("xbmcplugin")
    xbmcplugin.SORT_METHOD_NONE = 0

    def add_directory_item(_handle, url, listitem, isFolder=False):
        collected_items.append({
            "url": url,
            "label": getattr(listitem, "label", ""),
            "isFolder": isFolder,
            "properties": getattr(listitem, "properties", {}),
        })
        return True

    def set_resolved_url(_handle, succeeded, listitem):
        resolved_url["ok"] = bool(succeeded)
        resolved_url["url"] = getattr(listitem, "path", None)

    xbmcplugin.addDirectoryItem = add_directory_item
    xbmcplugin.endOfDirectory = lambda *args, **kwargs: None
    xbmcplugin.setResolvedUrl = set_resolved_url

    for name, mod in [
        ("xbmc", xbmc),
        ("xbmcaddon", xbmcaddon),
        ("xbmcgui", xbmcgui),
        ("xbmcplugin", xbmcplugin),
        ("xbmcvfs", xbmcvfs),
    ]:
        sys.modules[name] = mod

    for p in (addon_dir, os.path.join(addon_dir, "resources", "lib")):
        if os.path.isdir(p) and p not in sys.path:
            sys.path.insert(0, p)

    return {"items": collected_items, "resolved": resolved_url}

