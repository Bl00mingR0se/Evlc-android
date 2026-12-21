# EVLC: add-on engine, Kodi shim: the windows that an add-on draws itself (WindowXML, WindowXMLDialog, WindowDialog).
# EVLC does not draw skins. What a skin would show (the text of the labels, the progress bars, the buttons, the items of the lists and
# the properties of the window) is sent to the app as plain data (the host call "window"); the app shows it in a plain dialog and sends
# back what the person did (a tap on a button or on an item). The callbacks of the add-on (onInit, onClick, onAction) run here, in the
# thread of the add-on, while the add-on waits (doModal, xbmc.sleep, Monitor.waitForAbort): that is where Kodi runs them too.
# Without an app that can show windows (the host answers nothing) a window is "headless": onInit runs and that is all.
# Runs on Python 3.11 (32-bit ARM) and 3.13 (64-bit ARM): no newer syntax.
import json
import os
import re
import threading
import time
import xml.etree.ElementTree as ET
from itertools import count

from evlc_kodi import core

ACTION_NAV_BACK = 92
MAX_SKIN_BYTES = 1000000
MAX_SKIN_CONTROLS = 400
MAX_CONTROLS = 48        # controls that go to the app
MAX_BUTTONS = 12         # buttons of the skin that the add-on never touched
MAX_ITEMS = 300          # items of a list that go to the app
MAX_PROPS = 24           # properties of a window that go to the app
MAX_ITEM_PROPS = 10
MAX_EVENTS = 64          # events taken from one answer
MAX_TEXT = 2000
MAX_VALUE = 200
SYNC_WAIT_MS = 400       # how long the app may hold a call that waits for the person
MIN_GAP = 0.12           # seconds between two calls that only look for events (short sleeps do not call the app each time)
PUSH_GAP = 0.3           # seconds between two states that go to the app while the add-on is busy (see push)
MAX_DEPTH = 8            # callbacks inside callbacks (an add-on that sleeps inside onAction)

_IDS = count(1)
_RES_ORDER = ("1080i", "720p", "16x9", "4x3")
_LOCALIZE = re.compile(r"\$(?:LOCALIZE|ADDON)\[(?:[^\]\s]+\s+)?(\d+)\]")
_MARKUP = re.compile(r"\[/?(?:COLOR|B|I|UPPERCASE|LOWERCASE|CAPITALIZE|LIGHT|CR)[^\]]*\]", re.I)
_HIDDEN_PROP = re.compile(r"(art|thumb|poster|fanart|image|icon|logo|banner|clear)", re.I)

# the types of a skin file and what the app is told they are
_KIND_OF_SKIN = {
    "label": "label", "fadelabel": "label", "textbox": "textbox", "button": "button", "togglebutton": "button", "radiobutton": "toggle",
    "checkmark": "toggle", "progress": "progress", "list": "list", "fixedlist": "list", "wraplist": "list", "panel": "list",
    "epggrid": "list", "image": "image", "multiimage": "image", "slider": "slider", "sliderex": "slider", "edit": "edit",
    "group": "group", "grouplist": "group", "spincontrol": "spin", "spincontrolex": "spin",
}


def kind_of(skin_type):
    return _KIND_OF_SKIN.get(core.text_of(skin_type).strip().lower(), "")


def plain(s, limit=MAX_VALUE):
    """Text for the dialog of the app: Kodi's markup ([COLOR red], [B]) is dropped, the length is limited."""
    t = _MARKUP.sub("", core.text_of(s)).replace("\r", "")
    return t[:limit]


# ---------------------------------------------------------------- the skin file: which control has which id and type

def parse_skin(ctx, data):
    """{control id: (type, label)} of a skin file. A file with a document type definition is refused (no entities are expanded)."""
    low = data.lower()
    if b"<!doctype" in low or b"<!entity" in low:
        return {}
    try:
        root = ET.fromstring(data)
    except ET.ParseError:
        return {}
    strings = (ctx.addons.get(ctx.main_id) or {}).get("strings") or {}
    out = {}
    for el in root.iter("control"):
        typ = (el.get("type") or "").strip().lower()
        try:
            cid = int((el.get("id") or "").strip())
        except ValueError:
            continue
        if not typ or cid in out:
            continue
        label = ""
        for child in el:
            if child.tag == "label":
                t = _LOCALIZE.sub(lambda m: core.text_of(strings.get(m.group(1), "")), (child.text or "").strip())
                label = "" if "$" in t else t
                break
        out[cid] = (typ, label)
        if len(out) >= MAX_SKIN_CONTROLS:
            break
    return out


def _skin_files(script_path, skin, res, xml):
    root = os.path.join(script_path, "resources", "skins", skin or "Default")
    seen = []
    for r in (res,) + _RES_ORDER:
        if r:
            seen.append(os.path.join(root, r, xml))
    seen.append(os.path.join(root, xml))
    try:
        for d in sorted(os.listdir(root)):
            seen.append(os.path.join(root, d, xml))
    except OSError:
        pass
    return seen


def load_skin(ctx, script_path, skin, res, xml):
    """The controls of the skin file of a window, {} when the file is not there. Only files of the add-ons are read."""
    xml = core.text_of(xml)
    if not xml or "/" in xml or "\\" in xml or xml.startswith("."):
        return {}
    for p in _skin_files(core.text_of(script_path), core.text_of(skin) or "Default", core.text_of(res), xml):
        try:
            real = core.allowed_path(ctx, p)
            if not os.path.isfile(real) or os.path.getsize(real) > MAX_SKIN_BYTES:
                continue
            with open(real, "rb") as f:
                data = f.read(MAX_SKIN_BYTES + 1)
        except (OSError, ValueError, PermissionError):
            continue
        return parse_skin(ctx, data)
    return {}


# ---------------------------------------------------------------- the state of one window

class WindowState:
    """Everything that a window knows about itself that is not the add-on's own code."""

    def __init__(self):
        self.wid = next(_IDS)
        self.controls = {}
        self.props = {}
        self.focus = 0
        self.skin = None            # {id: (type, label)}, read at the first use
        self.skin_args = None       # (script path, skin, resolution, file)
        self.title = ""
        self.opened = False
        self.closed = False
        self.shown = False
        self.headless = False
        self.init_done = False
        self.dirty = True
        self.sent = None
        self.last_sync = 0.0
        self.next_id = 100001

    def ensure_skin(self, ctx):
        if self.skin is None:
            self.skin = load_skin(ctx, *self.skin_args) if self.skin_args else {}
        return self.skin

        def snapshot(self):
        """What the app shows: the properties of the window and the controls that carry something (see Control._snapshot)."""
        skin = self.skin or {}
        ids = set(self.controls)
        ids.update(i for i, (t, _l) in skin.items() if kind_of(t) == "button")
        controls = []
        buttons = 0
        for cid in sorted(ids):
            c = self.controls.get(cid)
            if c is not None:
                d = c._snapshot(skin.get(cid))
            else:
                d = {"id": cid, "type": "button", "label": plain(skin[cid][1]) or ("Button " + str(cid))}
            if d is None:
                continue
            if d["type"] == "button":
                buttons += 1
                if buttons > MAX_BUTTONS and c is None:
                    continue
            controls.append(d)
            if len(controls) >= MAX_CONTROLS:
                break
        props = {}
        raw_texts = []
        title = self.title
        for k, v in list(self.props.items()):
            k = core.text_of(k)
            full_v = plain(v, MAX_TEXT)
            short_v = plain(v)
            if full_v and not _HIDDEN_PROP.search(k) and not full_v.startswith(("special://", "/")):
                pk = plain(k, 60)
                props[pk] = short_v
                low_k = pk.lower()
                if not title and ("heading" in low_k or "title" in low_k):
                    title = short_v
                else:
                    raw_texts.append((pk, full_v))
                if len(props) >= MAX_PROPS:
                    break
        # Generic fallback: when a WindowXMLDialog sets only properties and no XML controls,
        # expose them as readable textbox controls so EVLC can render them for any add-on.
        if not controls and raw_texts:
            synth_id = self.next_id
            for _pk, full_v in raw_texts:
                if len(controls) >= MAX_CONTROLS:
                    break
                controls.append({"id": synth_id, "type": "textbox", "text": full_v})
                synth_id += 1
        return {"title": title, "props": props, "controls": controls, "focus": int(self.focus)}

    def state_to_send(self):
        """The state when it is not the one the app has, None when nothing changed since the last time."""
        if not self.dirty and self.sent is not None:
            return None
        state = self.snapshot()
        text = json.dumps(state, sort_keys=True, separators=(",", ":"))
        self.dirty = False
        if text == self.sent:
            return None
        self._pending = text
        return state

    def delivered(self):
        pending = getattr(self, "_pending", None)
        if pending is not None:
            self.sent = pending
            self._pending = None


# ---------------------------------------------------------------- showing, waiting, closing

def _top(ctx):
    for w in reversed(ctx.windows):
        if not w._ws().closed:
            return w
    return None


def _forget(ctx, win):
    try:
        ctx.windows.remove(win)
    except ValueError:
        pass


def _call(ctx, win, name, *args):
    """A callback of the add-on. Kodi logs an error in a callback and goes on; so does this (a feature that EVLC does not have ends the run)."""
    try:
        getattr(win, name)(*args)
    except (core.UnsupportedFeature, SystemExit):
        raise
    except Exception as e:  # the add-on's own error
        ctx.log(3, "error in " + name + ": " + type(e).__name__ + ": " + core.text_of(e)[:300])


def _init_once(ctx, win):
    ws = win._ws()
    if not ws.init_done:
        ws.init_done = True
        _call(ctx, win, "onInit")


def _host_open(ctx, win):
    ws = win._ws()
    ws.ensure_skin(ctx)
    state = ws.snapshot()
    answer = ctx.host.call("window", {"addon": ctx.main_id, "action": "open", "window": ws.wid, "state": state})
    ws.shown = isinstance(answer, dict) and answer.get("shown") is True
    ws.headless = not ws.shown
    ws.last_sync = time.monotonic()   # onInit follows at once: what it sets is sent with the next sync, not one call per change
    if ws.shown:
        ws.sent = json.dumps(state, sort_keys=True, separators=(",", ":"))
        ws.dirty = False


def _host_close(ctx, win):
    ws = win._ws()
    if ws.shown:
        ws.shown = False
        try:
            ctx.host.call("window", {"addon": ctx.main_id, "action": "close", "window": ws.wid})
        except Exception:  # the window is closed for the add-on anyway
            pass


def show(ctx, win, modal):
    """Window.show() (modal False) and Window.doModal() (modal True)."""
    ws = win._ws()
    if ws.closed or not ws.opened:
        ws.closed = False
        ws.opened = True
        ws.init_done = False
        ctx.windows.append(win)
        _host_open(ctx, win)
    if ws.headless:
        # nobody to show it to: onInit runs, which is all that a window that shuts itself (a "please wait" window) needs
        _init_once(ctx, win)
        if modal:
            still = not ws.closed
            _finish(ctx, win)
            if still:
                raise core.UnsupportedFeature("a window that waits for the person (the app cannot show windows here)")
        return
    if not modal:
        return  # onInit comes with the next pump, as in Kodi
    try:
        _init_once(ctx, win)
        while not ws.closed and not ctx.aborted:
            _sync(ctx, win, SYNC_WAIT_MS)
    finally:
        _finish(ctx, win)


def _finish(ctx, win):
    ws = win._ws()
    ws.closed = True
    _host_close(ctx, win)
    _forget(ctx, win)


def close(ctx, win):
    ws = win._ws()
    if ws.opened and not ws.closed:
        _finish(ctx, win)
    ws.closed = True


def close_all(ctx):
    """The end of a run: the windows that the add-on left open are closed."""
    for w in list(ctx.windows):
        try:
            _finish(ctx, w)
        except Exception:
            pass


def push(ctx, win):
    """The add-on changed a control or a property. When the app has not heard from this window for a moment, the new state goes over at once:
    an add-on that is busy for a while (a network call, a loop) still shows progress. Only the add-on's own thread does this, and only for
    the window on top; everything else waits for the next pump."""
    ws = win._ws()
    ws.dirty = True
    now = time.monotonic()
    if not ws.shown or ws.closed or now - ws.last_sync < PUSH_GAP or threading.get_ident() != ctx.main_thread or ctx.windows[-1:] != [win]:
        return
    state = ws.state_to_send()
    if state is None:
        return
    ws.last_sync = now
    answer = ctx.host.call("window", {"addon": ctx.main_id, "action": "state", "window": ws.wid, "state": state})
    if isinstance(answer, dict):
        ws.delivered()
    else:
        ws.dirty = True


def _gone(ctx, win):
    """The person left (the dialog was dismissed or the app went): the add-on gets the back action once, and the window closes."""
    ws = win._ws()
    if ws.closed:
        return
    _call(ctx, win, "onAction", win._make_action(ACTION_NAV_BACK))
    if not ws.closed:
        _finish(ctx, win)


def _sync(ctx, win, wait_ms):
    """One call to the app: the new state goes over, what the person did comes back and runs the callbacks."""
    ws = win._ws()
    args = {"addon": ctx.main_id, "action": "sync", "window": ws.wid, "wait": int(max(0, wait_ms))}
    state = ws.state_to_send()
    if state is not None:
        args["state"] = state
    ws.last_sync = time.monotonic()
    answer = ctx.host.call("window", args)
    if not isinstance(answer, dict):
        _gone(ctx, win)
        return
    ws.delivered()
    events = answer.get("events")
    if isinstance(events, list):
        for ev in events[:MAX_EVENTS]:
            if ws.closed:
                break
            _dispatch(ctx, win, ev)
    if answer.get("closed") is True:
        _gone(ctx, win)


def _int(v, default=-1):
    return v if isinstance(v, int) and not isinstance(v, bool) else default


def _dispatch(ctx, win, ev):
    if not isinstance(ev, dict):
        return
    ws = win._ws()
    kind = ev.get("type")
    cid = _int(ev.get("id"))
    ctrl = _int(ev.get("control"), 0)
    pos = _int(ev.get("position"))
    on_list = cid if kind == "click" else ctrl
    if pos >= 0 and on_list > 0:
        c = ws.controls.get(on_list)
        if c is not None and c._items is not None and pos < len(c._items):
            c._pos = pos
    if kind == "click" and cid >= 0:
        ws.focus = cid
        c = ws.controls.get(cid)
        if c is not None and "selected" in ev:
            c._on = ev.get("selected") is True
        ws.dirty = True
        _call(ctx, win, "onClick", cid)
    elif kind == "action" and cid >= 0:
        if ctrl > 0:
            ws.focus = ctrl
        _call(ctx, win, "onAction", win._make_action(cid))
    elif kind == "focus" and cid >= 0:
        ws.focus = cid
        _call(ctx, win, "onFocus", cid)


def pump(ctx, wait_ms=0):
    """Called where the add-on waits. Runs onInit of a window that was shown without doModal, asks the app for what the person did and runs
    the callbacks. Returns True when the call to the app held the add-on for the time (the app waits for events), False when nothing was
    asked and the caller has to wait itself."""
    if not ctx.windows or threading.get_ident() != ctx.main_thread or ctx.pump_depth >= MAX_DEPTH:
        return False
    top = _top(ctx)
    if top is None or top._ws().headless:
        return False
    ws = top._ws()
    ctx.pump_depth += 1
    try:
        _init_once(ctx, top)
        if ws.closed:
            return False
        if wait_ms < MIN_GAP * 1000 and time.monotonic() - ws.last_sync < MIN_GAP:
            return False
        started = time.monotonic()
        _sync(ctx, top, wait_ms)
        return time.monotonic() - started >= wait_ms / 1000.0 * 0.9
    finally:
        ctx.pump_depth -= 1
