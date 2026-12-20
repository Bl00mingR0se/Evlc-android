# EVLC: add-on engine, Kodi shim: the xbmcgui module. Items of a list are collected as data; dialogs are questions to the app (the app
# draws them and sends the answer back); the windows that an add-on draws itself (WindowXML...) are shown by the app in a plain dialog,
# see evlc_kodi.windows.
import os

import xbmc as _xbmc
from evlc_kodi import core, windows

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


class Control:
    """A control of a window. What the add-on sets on it is kept: the app shows the labels, progress bars, buttons and lists of a window in a
    plain dialog (see evlc_kodi.windows). What only matters for the look (colours, animations, positions) is accepted and ignored."""
    _kind = ""
    _LABEL_ARG = None
    _cid = 0
    _win = None
    _label = ""
    _label2 = ""
    _text = ""
    _image = ""
    _percent = 0.0
    _items = None
    _pos = -1
    _on = False
    _visible = True
    _enabled = True
    _touched = False

    def __init__(self, *args, **kwargs):
        label = kwargs.get("label")
        if label is None and self._LABEL_ARG is not None and len(args) > self._LABEL_ARG:
            label = args[self._LABEL_ARG]
        if isinstance(label, (str, bytes)) and label:
            self._label = core.text_of(label)
            self._touched = True

    def __getattr__(self, name):
        if name.startswith("_"):
            raise AttributeError(name)
        return lambda *args, **kwargs: None

    def _changed(self):
        w = self._win
        if w is not None:
            windows.push(core.current(), w)

    def _list(self):
        if self._items is None:
            self._items = []
        return self._items

    def _guess(self):
        if self._items:
            return "list"
        if self._text:
            return "textbox"
        if self._percent:
            return "progress"
        if self._label or self._label2:
            return "label"
        return ""

    def _snapshot(self, skin_entry=None):
        """What the app shows of this control, None when there is nothing to show."""
        kind = self._kind or self._guess()
        cid = self._cid
        if kind == "list":
            items = list(self._items or [])
            if not items:
                return None
            out = []
            for li in items[:windows.MAX_ITEMS]:
                props = {}
                for k, v in list(getattr(li, "_props", {}).items())[:windows.MAX_ITEM_PROPS]:
                    v = windows.plain(v, 80)
                    if v:
                        props[windows.plain(k, 40)] = v
                out.append({"label": windows.plain(li.getLabel()), "label2": windows.plain(li.getLabel2()), "props": props})
            return {"id": cid, "type": "list", "items": out, "position": self._pos}
        if kind in ("progress", "slider"):
            if not self._touched:
                return None
            return {"id": cid, "type": "progress", "percent": int(round(self._percent))}
        if kind == "textbox":
            return {"id": cid, "type": "textbox", "text": windows.plain(self._text, windows.MAX_TEXT)} if self._text else None
        if kind in ("label", "edit"):
            if not (self._label or self._label2):
                return None
            return {"id": cid, "type": "label", "label": windows.plain(self._label, windows.MAX_TEXT), "label2": windows.plain(self._label2)}
        if kind == "button":
            label = self._label or (skin_entry[1] if skin_entry else "")
            return {"id": cid, "type": "button", "label": windows.plain(label) or ("Button " + str(cid))}
        if kind == "toggle":
            label = self._label or (skin_entry[1] if skin_entry else "")
            return {"id": cid, "type": "toggle", "label": windows.plain(label) or ("Option " + str(cid)), "on": bool(self._on)}
        return None

    def getId(self):
        return self._cid

    def setVisible(self, visible):
        self._visible = bool(visible)

    def isVisible(self):
        return self._visible

    def setEnabled(self, enabled):
        self._enabled = bool(enabled)

    def isEnabled(self):
        return self._enabled

    # ---- labels and buttons
    def getLabel(self):
        return self._label

    def getLabel2(self):
        return self._label2

    def setLabel(self, label=None, font=None, textColor=None, disabledColor=None, shadowColor=None, focusedColor=None, label2=None):
        if label is not None:
            self._label = core.text_of(label)
        if label2 is not None:
            self._label2 = core.text_of(label2)
        self._touched = True
        self._changed()

    def addLabel(self, label):
        self._label = core.text_of(label)
        self._touched = True
        self._changed()

    # ---- text boxes and edit fields
    def getText(self):
        return self._text

    def setText(self, text):
        self._text = core.text_of(text)
        self._touched = True
        self._changed()

    # ---- progress bars and sliders
    def getPercent(self):
        return self._percent

    def setPercent(self, pct):
        try:
            p = float(pct)
        except (TypeError, ValueError):
            p = 0.0
        self._percent = min(100.0, max(0.0, p))
        self._touched = True
        self._changed()

    # ---- radio buttons and check marks
    def isSelected(self):
        return self._on

    def setSelected(self, selected):
        self._on = bool(selected)
        self._changed()

    # ---- pictures
    def setImage(self, filename, useCache=True):
        self._image = core.text_of(filename)

    # ---- lists
    def addItem(self, item, sendMessage=True):
        li = item if hasattr(item, "getLabel") else ListItem(core.text_of(item))
        items = self._list()
        if len(items) < core.MAX_ITEMS:
            items.append(li)
        if self._pos < 0:
            self._pos = 0
        self._touched = True
        self._changed()

    def addItems(self, items):
        for li in list(items or []):
            self.addItem(li)

    def removeItem(self, index):
        items = self._list()
        i = core.to_int(index, -1)
        if 0 <= i < len(items):
            del items[i]
            self._pos = min(self._pos, len(items) - 1)
            self._changed()

    def reset(self):
        self._items = None
        self._pos = -1
        self._text = ""
        if self._kind == "label":
            self._label = ""
        self._changed()

    def size(self):
        return len(self._items or [])

    def getSelectedPosition(self):
        return self._pos if self._items else -1

    def selectItem(self, item):
        i = core.to_int(item, -1)
        if self._items and 0 <= i < len(self._items):
            self._pos = i
            self._changed()

    def getSelectedItem(self):
        items = self._items or []
        return items[self._pos] if 0 <= self._pos < len(items) else ListItem()

    def getListItem(self, index):
        items = self._items or []
        i = core.to_int(index, -1)
        if not 0 <= i < len(items):
            raise IndexError("Index out of range")
        return items[i]


class ControlLabel(Control):
    _kind = "label"
    _LABEL_ARG = 4


class ControlFadeLabel(Control):
    _kind = "label"


class ControlTextBox(Control):
    _kind = "textbox"


class ControlButton(Control):
    _kind = "button"
    _LABEL_ARG = 4


class ControlRadioButton(Control):
    _kind = "toggle"
    _LABEL_ARG = 4


class ControlCheckMark(Control):
    _kind = "toggle"
    _LABEL_ARG = 4


class ControlEdit(Control):
    _kind = "edit"
    _LABEL_ARG = 4


class ControlImage(Control):
    _kind = "image"

    def __init__(self, *args, **kwargs):
        Control.__init__(self, *args, **kwargs)
        name = kwargs.get("filename", args[4] if len(args) > 4 else "")
        if isinstance(name, str):
            self._image = name


class ControlProgress(Control):
    _kind = "progress"


class ControlSlider(Control):
    _kind = "slider"


class ControlList(Control):
    _kind = "list"


class ControlGroup(Control):
    _kind = "group"


class ControlSpin(Control):
    _kind = "spin"


_CLASS_OF_KIND = {"label": ControlLabel, "textbox": ControlTextBox, "button": ControlButton, "toggle": ControlRadioButton, "progress": ControlProgress,
                  "list": ControlList, "image": ControlImage, "slider": ControlSlider, "edit": ControlEdit, "group": ControlGroup, "spin": ControlSpin}


class Window:
    """Window properties of the real windows (10000, the home window) live for the whole session: add-ons use them to talk to each other.
    A window that an add-on draws itself (WindowXML, WindowXMLDialog, WindowDialog) has its own properties and controls; EVLC shows what
    they hold in a plain dialog (see evlc_kodi.windows)."""
    _custom = False
    _id = -1

    def __init__(self, existingWindowId=-1):
        self._id = existingWindowId

    # ---- what EVLC keeps of the window (it must not depend on __init__ having run: a subclass may not call it)
    def _ws(self):
        ws = self.__dict__.get("_evlc_ws")
        if ws is None:
            ws = windows.WindowState()
            self.__dict__["_evlc_ws"] = ws
        return ws

    def _make_action(self, action_id):
        return Action(action_id)

    def _read(self):
        return self._ws().props if self._custom else core.WINDOW_PROPERTIES.get(self._id, {})

    def getProperty(self, key):
        return self._read().get(core.text_of(key), "")

    def setProperty(self, key, value):
        if self._custom:
            self._ws().props[core.text_of(key)] = core.text_of(value)
            windows.push(core.current(), self)
        else:
            core.WINDOW_PROPERTIES.setdefault(self._id, {})[core.text_of(key)] = core.text_of(value)

    def clearProperty(self, key):
        self._read().pop(core.text_of(key), None)
        if self._custom:
            self._ws().dirty = True

    def clearProperties(self):
        if self._custom:
            self._ws().props.clear()
            self._ws().dirty = True
        else:
            core.WINDOW_PROPERTIES.pop(self._id, None)

    def getFocusId(self):
        return self._ws().focus if self._custom else 0

    def getFocus(self):
        return self.getControl(self.getFocusId())

    def setFocusId(self, iControlId):
        if self._custom:
            self._ws().focus = core.to_int(iControlId)
            self._ws().dirty = True

    def setFocus(self, pControl):
        if pControl is not None:
            self.setFocusId(pControl.getId())

    def getControl(self, iControlId):
        ws = self._ws()
        cid = core.to_int(iControlId)
        c = ws.controls.get(cid)
        if c is None:
            typ, _label = ws.ensure_skin(core.current()).get(cid, ("", ""))
            c = _CLASS_OF_KIND.get(windows.kind_of(typ), Control)()
            c._cid = cid
            c._win = self
            ws.controls[cid] = c
        return c

    def addControl(self, pControl):
        ws = self._ws()
        if pControl is None:
            return
        if not pControl._cid:
            while ws.next_id in ws.controls:
                ws.next_id += 1
            pControl._cid = ws.next_id
            ws.next_id += 1
        pControl._win = self
        ws.controls[pControl._cid] = pControl
        ws.dirty = True

    def addControls(self, pControls):
        for c in list(pControls or []):
            self.addControl(c)

    def removeControl(self, pControl):
        if pControl is not None:
            self._ws().controls.pop(pControl.getId(), None)
            self._ws().dirty = True

    def removeControls(self, pControls):
        for c in list(pControls or []):
            self.removeControl(c)

    def getWidth(self):
        return 1920

    def getHeight(self):
        return 1080

    def getResolution(self):
        return 0

    def setCoordinateResolution(self, res):
        pass

    def show(self):
        windows.show(core.current(), self, False)

    def doModal(self):
        windows.show(core.current(), self, True)

    def close(self):
        windows.close(core.current(), self)

    def onInit(self):
        pass

    def onAction(self, action):
        pass

    def onClick(self, controlId):
        pass

    def onFocus(self, controlId):
        pass


class WindowDialog(Window):
    _custom = True

    def __init__(self, *args, **kwargs):
        Window.__init__(self, -1)


class WindowXML(Window):
    _custom = True

    def __init__(self, xmlFilename="", scriptPath="", defaultSkin="Default", defaultRes="720p", isMedia=False, *args, **kwargs):
        Window.__init__(self, -1)
        ws = self._ws()
        ws.skin_args = (core.text_of(scriptPath), core.text_of(defaultSkin), core.text_of(defaultRes), core.text_of(xmlFilename))
        name = os.path.splitext(os.path.basename(core.text_of(xmlFilename)))[0].replace("_", " ").strip()
        ws.title = (name[:1].upper() + name[1:])[:64]

    # ---- the list of a media window (control 50)
    def _main_list(self):
        return self.getControl(50)

    def getCurrentListPosition(self):
        return self._main_list().getSelectedPosition()

    def setCurrentListPosition(self, position):
        self._main_list().selectItem(position)

    def getListSize(self):
        return self._main_list().size()

    def getListItem(self, position):
        return self._main_list().getListItem(position)

    def addItem(self, item, position=-1):
        self._main_list().addItem(item)

    def addItems(self, items):
        self._main_list().addItems(items)

    def removeItem(self, position):
        self._main_list().removeItem(position)

    def clearList(self):
        self._main_list().reset()


class WindowXMLDialog(WindowXML):
    pass
