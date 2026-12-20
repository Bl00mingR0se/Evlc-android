# EVLC: add-on engine, Kodi shim: the xbmcgui module. Items of a list are collected as data; dialogs are questions to the app (the app
# draws them and sends the answer back); windows that an add-on draws itself (WindowXML) do not exist in EVLC.
import xbmc as _xbmc
from evlc_kodi import core

ACTION_NONE = 0
ACTION_MOVE_LEFT = 1
ACTION_MOVE_RIGHT = 2
ACTION_MOVE_UP = 3
ACTION_MOVE_DOWN = 4
ACTION_PAGE_UP = 5
ACTION_PAGE_DOWN = 6
ACTION_SELECT_ITEM = 7
ACTION_HIGHLIGHT_ITEM = 8
ACTION_PARENT_DIR = 9
ACTION_PREVIOUS_MENU = 10
ACTION_SHOW_INFO = 11
ACTION_PAUSE = 12
ACTION_STOP = 13
ACTION_NEXT_ITEM = 14
ACTION_PREV_ITEM = 15
ACTION_PLAYER_PLAY = 79
ACTION_MOUSE_LEFT_CLICK = 100
ACTION_MOUSE_RIGHT_CLICK = 101
ACTION_MOUSE_MIDDLE_CLICK = 102
ACTION_MOUSE_DOUBLE_CLICK = 103
ACTION_NAV_BACK = 92
ACTION_BACKSPACE = 110
ACTION_CONTEXT_MENU = 117
ACTION_TOUCH_TAP = 401
ACTION_TOUCH_LONGPRESS = 411
KEY_BUTTON_BACK = 275
KEY_ENTER = 61453
KEY_ESC = 61467

INPUT_ALPHANUM = 0
INPUT_NUMERIC = 1
INPUT_DATE = 2
INPUT_TIME = 3
INPUT_IPADDRESS = 4
INPUT_PASSWORD = 5
PASSWORD_VERIFY = 1
ALPHANUM_HIDE_INPUT = 2

DLG_YESNO_NO_BTN = 0
DLG_YESNO_YES_BTN = 1
DLG_YESNO_CUSTOM_BTN = 2

NOTIFICATION_INFO = "info"
NOTIFICATION_WARNING = "warning"
NOTIFICATION_ERROR = "error"
ICON_INFO = "info"
ICON_WARNING = "warning"
ICON_ERROR = "error"

_INPUT_NAMES = {INPUT_ALPHANUM: "alphanum", INPUT_NUMERIC: "numeric", INPUT_DATE: "date", INPUT_TIME: "time", INPUT_IPADDRESS: "ip",
                INPUT_PASSWORD: "password"}


def getCurrentWindowId():
    return 10025


def getCurrentWindowDialogId():
    return 9999


def getScreenHeight():
    return 1080


def getScreenWidth():
    return 1920


class ListItem:
    """One entry of a list. Everything an add-on sets on it is kept as data and leaves the engine as part of the IR listing."""

    def __init__(self, label="", label2="", path="", offscreen=False):
        self._label = core.text_of(label)
        self._label2 = core.text_of(label2)
        self._path = core.text_of(path)
        self._art = {}
        self._info = {}
        self._props = {}
        self._context = []
        self._subtitles = []
        self._folder = None
        self._selected = False
        self._mime = ""

    def getLabel(self):
        return self._label

    def setLabel(self, label):
        self._label = core.text_of(label)

    def getLabel2(self):
        return self._label2

    def setLabel2(self, label):
        self._label2 = core.text_of(label)

    def getPath(self):
        return self._path

    def setPath(self, path):
        self._path = core.text_of(path)

    def setArt(self, dictionary):
        for k, v in dict(dictionary or {}).items():
            self._art[core.text_of(k)] = core.text_of(v)

    def getArt(self, key):
        return self._art.get(core.text_of(key), "")

    def setThumbnailImage(self, thumb):
        self._art["thumb"] = core.text_of(thumb)

    def setIconImage(self, icon):
        self._art["icon"] = core.text_of(icon)

    def setInfo(self, type, infoLabels):
        for k, v in dict(infoLabels or {}).items():
            self._info[core.text_of(k).lower()] = v

    def getVideoInfoTag(self):
        return _xbmc.InfoTagVideo(self._info)

    def getMusicInfoTag(self):
        return _xbmc.InfoTagMusic(self._info)

    def getProperty(self, key):
        return self._props.get(core.text_of(key), "")

    def setProperty(self, key, value):
        self._props[core.text_of(key)] = core.text_of(value)

    def setProperties(self, dictionary):
        for k, v in dict(dictionary or {}).items():
            self.setProperty(k, v)

    def addContextMenuItems(self, items, replaceItems=False):
        if replaceItems:
            self._context = []
        self._context.extend(list(items or []))

    def setContentLookup(self, enable):
        pass

    def setMimeType(self, mimetype):
        self._mime = core.text_of(mimetype)

    def getMimeType(self):
        return self._mime

    def setSubtitles(self, subtitleFiles):
        self._subtitles = [core.text_of(s) for s in (subtitleFiles or [])]

    def setIsFolder(self, isFolder):
        self._folder = bool(isFolder)

    def isFolder(self):
        return bool(self._folder)

    def select(self, selected):
        self._selected = bool(selected)

    def isSelected(self):
        return self._selected

    def setUniqueIDs(self, values, defaultrating=""):
        self._info["uniqueids"] = dict(values or {})

    def getUniqueID(self, key):
        return core.text_of((self._info.get("uniqueids") or {}).get(key, ""))

    def setRating(self, type, rating, votes=0, defaultt=False):
        self._info["rating"] = rating

    def setCast(self, actors):
        self._info["cast"] = list(actors or [])

    def addStreamInfo(self, cType, dictionary):
        pass

    def setDateTime(self, dateTime):
        pass

    def getDuration(self):
        return core.to_int(self._info.get("duration"))


def _label_of(x):
    return x.getLabel() if hasattr(x, "getLabel") else core.text_of(x)


def _lines(message, extra):
    return "\n".join(p for p in [core.text_of(message)] + [core.text_of(x) for x in extra if x] if p != "")


class Dialog:
    """A question to the person, drawn by the app. The answer comes back; a cancelled dialog gives the answer Kodi gives then."""

    def ok(self, heading, message, *args, **kwargs):
        core.current().ask("ok", heading, _lines(message, args))
        return True

    def yesno(self, heading, message, nolabel="", yeslabel="", autoclose=0, defaultbutton=0):
        a = core.current().ask("yesno", heading, message, options=[nolabel or "No", yeslabel or "Yes"])
        return a is True

    def yesnocustom(self, heading, message, customlabel, nolabel="", yeslabel="", autoclose=0, defaultbutton=0):
        a = core.current().ask("select", heading, message, options=[nolabel or "No", yeslabel or "Yes", customlabel])
        return a if isinstance(a, int) and not isinstance(a, bool) and 0 <= a <= 2 else -1

    def select(self, heading, list, autoclose=0, preselect=-1, useDetails=False):
        labels = [_label_of(x) for x in list]
        a = core.current().ask("select", heading, options=labels, default=str(preselect) if preselect is not None and preselect >= 0 else "")
        return a if isinstance(a, int) and not isinstance(a, bool) and 0 <= a < len(labels) else -1

    def multiselect(self, heading, options, autoclose=0, preselect=None, useDetails=False):
        labels = [_label_of(x) for x in options]
        a = core.current().ask("multiselect", heading, options=labels)
        if isinstance(a, list):
            return [i for i in a if isinstance(i, int) and not isinstance(i, bool) and 0 <= i < len(labels)]
        return None

    def input(self, heading, defaultt="", type=INPUT_ALPHANUM, option=0, autoclose=0):
        hidden = type == INPUT_PASSWORD or option == ALPHANUM_HIDE_INPUT
        a = core.current().ask("input", heading, default=defaultt, hidden=hidden, input_type=_INPUT_NAMES.get(type, "alphanum"))
        return a if isinstance(a, str) else ""

    def numeric(self, type, heading, defaultt="", bHiddenInput=False):
        kind = {0: "numeric", 1: "date", 2: "time", 3: "ip"}.get(type, "numeric")
        a = core.current().ask("input", heading, default=defaultt, hidden=bool(bHiddenInput), input_type=kind)
        return a if isinstance(a, str) else ""

    def notification(self, heading, message, icon="", time=5000, sound=True):
        core.current().ask("notification", heading, message)
        return True

    def textviewer(self, heading, text, usemono=False):
        core.current().ask("ok", heading, text)

    def contextmenu(self, list):
        return self.select("", list)

    def browse(self, type, heading, shares, mask="", useThumbs=False, treatAsFolder=False, defaultt="", enableMultiple=False):
        core.current().log(2, "Dialog.browse is not available in EVLC")
        return defaultt or ""

    def colorpicker(self, heading, selectedcolor="", colorfile="", colors=""):
        return ""


class DialogProgress:
    def __init__(self):
        self._canceled = False

    def _send(self, action, percent=0, heading="", text=""):
        ctx = core.current()
        a = ctx.host.call("progress", {"addon": ctx.main_id, "action": action, "heading": core.text_of(heading), "percent": core.to_int(percent),
                                       "text": core.text_of(text)})
        if isinstance(a, dict) and a.get("canceled"):
            self._canceled = True

    def create(self, heading, message=""):
        self._canceled = False
        self._send("create", 0, heading, message)

    def update(self, percent, message=None, *args):
        self._send("update", percent, "", _lines(message or "", args))

    def iscanceled(self):
        return self._canceled

    def close(self):
        self._send("close")


class DialogProgressBG:
    def __init__(self):
        self._open = False

    def create(self, heading, message=""):
        self._open = True
        ctx = core.current()
        ctx.host.call("progress", {"addon": ctx.main_id, "action": "create", "heading": core.text_of(heading), "percent": 0, "text": core.text_of(message)})

    def update(self, percent=0, heading="", message=""):
        ctx = core.current()
        ctx.host.call("progress", {"addon": ctx.main_id, "action": "update", "heading": core.text_of(heading), "percent": core.to_int(percent),
                                   "text": core.text_of(message)})

    def close(self):
        self._open = False
        ctx = core.current()
        ctx.host.call("progress", {"addon": ctx.main_id, "action": "close", "heading": "", "percent": 0, "text": ""})

    def isFinished(self):
        return not self._open


class Action:
    def __init__(self, action_id=0):
        self._id = action_id

    def getId(self):
        return self._id

    def getButtonCode(self):
        return 0

    def getAmount1(self):
        return 0.0

    def getAmount2(self):
        return 0.0


class Window:
    """Window properties live for the whole session (add-ons use window 10000 to talk to each other). Showing a window is not possible."""

    def __init__(self, existingWindowId=-1):
        self._id = existingWindowId

    def getProperty(self, key):
        return core.WINDOW_PROPERTIES.get(self._id, {}).get(core.text_of(key), "")

    def setProperty(self, key, value):
        core.WINDOW_PROPERTIES.setdefault(self._id, {})[core.text_of(key)] = core.text_of(value)

    def clearProperty(self, key):
        core.WINDOW_PROPERTIES.get(self._id, {}).pop(core.text_of(key), None)

    def clearProperties(self):
        core.WINDOW_PROPERTIES.pop(self._id, None)

    def getFocusId(self):
        return 0

    def getFocus(self):
        return Control()

    def setFocusId(self, iControlId):
        pass

    def getControl(self, iControlId):
        return Control()

    def getWidth(self):
        return 1920

    def getHeight(self):
        return 1080

    def getResolution(self):
        return 0

    def show(self):
        raise core.UnsupportedFeature("a window drawn by the add-on")

    def doModal(self):
        raise core.UnsupportedFeature("a window drawn by the add-on")

    def close(self):
        pass

    def onInit(self):
        pass

    def onAction(self, action):
        pass

    def onClick(self, controlId):
        pass

    def onFocus(self, controlId):
        pass


class WindowDialog(Window):
    def __init__(self, *args, **kwargs):
        Window.__init__(self, -1)

    def addControl(self, pControl):
        pass

    def addControls(self, pControls):
        pass

    def removeControl(self, pControl):
        pass


class WindowXML(Window):
    def __init__(self, xmlFilename="", scriptPath="", defaultSkin="Default", defaultRes="720p", isMedia=False, *args, **kwargs):
        Window.__init__(self, -1)


class WindowXMLDialog(WindowXML):
    pass


class Control:
    """Controls belong to windows that EVLC does not draw: they exist so that an add-on can be loaded, and do nothing."""

    def __init__(self, *args, **kwargs):
        pass

    def __getattr__(self, name):
        if name.startswith("__"):
            raise AttributeError(name)
        return lambda *args, **kwargs: None


class ControlButton(Control):
    pass


class ControlCheckMark(Control):
    pass


class ControlEdit(Control):
    pass


class ControlFadeLabel(Control):
    pass


class ControlGroup(Control):
    pass


class ControlImage(Control):
    pass


class ControlLabel(Control):
    pass


class ControlList(Control):
    pass


class ControlProgress(Control):
    pass


class ControlRadioButton(Control):
    pass


class ControlSlider(Control):
    pass


class ControlSpin(Control):
    pass


class ControlTextBox(Control):
    pass
