# EVLC: add-on engine, Kodi shim: the xbmcaddon module. Settings and facts of an add-on come from the app (it reads addon.xml,
# settings.xml and the language files); Python only asks.
from evlc_kodi import core


class Addon:
    def __init__(self, id=None):
        ctx = core.current()
        self._id = core.text_of(id) if id else ctx.main_id
        if ctx.main_id and self._id not in ctx.addons:
            raise RuntimeError("Unknown addon id '%s'." % self._id)

    def _a(self):
        return core.current().addons.get(self._id) or {}

    def getAddonInfo(self, id):
        a = self._a()
        key = core.text_of(id).lower()
        if key == "id":
            return self._id
        if key in ("path", "profile", "name", "version"):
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
