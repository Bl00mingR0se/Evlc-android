# EVLC: add-on engine, Kodi shim: the xbmcaddon module. Settings and facts of an add-on come from the app (it reads addon.xml,
# settings.xml and the language files); Python only asks.
from evlc_kodi import core

# EVLC: the add-ons that Kodi has built in (name, version). An add-on asks for them to learn which Kodi it runs in:
# Addon("xbmc.addon").getAddonInfo("version") (Otaku does it as it starts). The version is the one that System.BuildVersion tells.
CORE_ADDONS = {
    "xbmc.addon": ("Kodi add-on API", "20.5.0"),
    "xbmc.python": ("Kodi Python API", "3.0.1"),
    "xbmc.gui": ("Kodi GUI API", "5.17.0"),
    "xbmc.json": ("Kodi JSON-RPC API", "13.5.0"),
    "xbmc.metadata": ("Kodi metadata API", "2.1.0"),
    "xbmc.core": ("Kodi core API", "0.1.0"),
    "inputstream.adaptive": ("InputStream Adaptive (built into EVLC)", "20.3.18"),
}


class Addon:
    def __init__(self, id=None):
        ctx = core.current()
        self._id = core.text_of(id) if id else ctx.main_id
        if ctx.main_id and self._id not in ctx.addons and self._id not in CORE_ADDONS:
            raise RuntimeError("Unknown addon id '%s'." % self._id)

    def _a(self):
        a = core.current().addons.get(self._id)
        if a is None and self._id in CORE_ADDONS:
            name, version = CORE_ADDONS[self._id]
            return {"name": name, "version": version, "path": "", "profile": "", "info": {"summary": name}}
        return a or {}

    def getAddonInfo(self, id):
        a = self._a()
        key = core.text_of(id).lower()
        if key == "id":
            return self._id
        if key in ("path", "profile"):
            val = core.text_of(a.get(key, ""))
            return val if (not val or val.endswith("/")) else val + "/"
        if key in ("name", "version"):
            return core.text_of(a.get(key, ""))
        return core.text_of((a.get("info") or {}).get(key, ""))

    def getLocalizedString(self, id):
        return core.text_of((self._a().get("strings") or {}).get(core.text_of(core.to_int(id)), ""))

    def getSetting(self, id):
        return core.current().get_setting(self._id, id)

    def getSettingBool(self, id):
        return self.getSetting(id).strip().lower() in ("true", "1")

    def getSettingInt(self, id):
        return core.to_int(self.getSetting(id))

    def getSettingNumber(self, id):
        try:
            return float(self.getSetting(id))
        except ValueError:
            return 0.0

    def getSettingString(self, id):
        return self.getSetting(id)

    def setSetting(self, id, value):
        core.current().set_setting(self._id, id, value)

    def setSettingBool(self, id, value):
        return core.current().set_setting(self._id, id, bool(value))

    def setSettingInt(self, id, value):
        return core.current().set_setting(self._id, id, core.to_int(value))

    def setSettingNumber(self, id, value):
        return core.current().set_setting(self._id, id, float(value))

    def setSettingString(self, id, value):
        return core.current().set_setting(self._id, id, core.text_of(value))

    def openSettings(self):
        ctx = core.current()
        ctx.host.call("open_settings", {"addon": self._id})

    def getSettings(self):
        return Settings(self._id)


class Settings:
    def __init__(self, addon_id):
        self._addon = Addon(addon_id)

    def getBool(self, id):
        return self._addon.getSettingBool(id)

    def getInt(self, id):
        return self._addon.getSettingInt(id)

    def getNumber(self, id):
        return self._addon.getSettingNumber(id)

    def getString(self, id):
        return self._addon.getSettingString(id)

    def setBool(self, id, value):
        return self._addon.setSettingBool(id, value)

    def setInt(self, id, value):
        return self._addon.setSettingInt(id, value)

    def setNumber(self, id, value):
        return self._addon.setSettingNumber(id, value)

    def setString(self, id, value):
        return self._addon.setSettingString(id, value)

    # EVLC: the list methods of Settings (Kodi 20). Kodi defaults to "," as the list delimiter in settings.xml, while some add-ons use "|".
    def _items(self, id):
        text = self._addon.getSetting(id)
        if not text:
            return []
        sep = "|" if "|" in text and "," not in text else ","
        return [part.strip() for part in text.split(sep)]

    def _put(self, id, items):
        return core.current().set_setting(self._addon._id, id, ",".join(items))

    def getStringList(self, id):
        return self._items(id)

    def getIntList(self, id):
        return [core.to_int(p) for p in self._items(id)]

    def getNumberList(self, id):
        out = []
        for p in self._items(id):
            try:
                out.append(float(p))
            except ValueError:
                out.append(0.0)
        return out

    def getBoolList(self, id):
        return [p.strip().lower() in ("true", "1") for p in self._items(id)]

    def setStringList(self, id, values):
        return self._put(id, [core.text_of(v) for v in values])

    def setIntList(self, id, values):
        return self._put(id, [str(core.to_int(v)) for v in values])

    def setNumberList(self, id, values):
        return self._put(id, [repr(float(v)) for v in values])

    def setBoolList(self, id, values):
        return self._put(id, ["true" if v else "false" for v in values])
