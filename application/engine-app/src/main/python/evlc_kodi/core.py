# EVLC: add-on engine, Kodi shim: the state of one add-on run, the doorway to EVLC and the plain-data messages (IR) that leave the engine.
# Runs on Python 3.11 (32-bit ARM) and 3.13 (64-bit ARM): no newer syntax.
import os
import re
import threading
import urllib.parse

IR_VERSION = 1
MAX_ITEMS = 5000    # the app keeps 2000; this only stops a runaway add-on from filling the memory of the engine
MAX_LOG = 300       # log lines kept for the activity log of the add-on
ART_KEYS = ("thumb", "poster", "fanart", "banner", "clearlogo", "clearart", "icon", "landscape", "discart", "keyart")
MEDIA_TYPES = ("video", "movie", "tvshow", "season", "episode", "musicvideo", "music", "song", "album", "artist", "set")
# EVLC: the content types of a listing; the app (AddonIr.CONTENT_TYPES) has to know every one of them (checked by ShimContractTest)
CONTENT_TYPES = ("files", "songs", "artists", "albums", "movies", "tvshows", "seasons", "episodes", "musicvideos", "videos", "images", "games")


class Host:
    """The doorway to EVLC. Everything an add-on does that reaches outside the engine goes through call(op, args): plain data in,
    plain data out. Ops: dialog (an IR dialog message, answer {"result": ...}), progress, setting_set, open_settings, builtin.
    The network is not an op: a connection comes from open_connection (see evlc_kodi.net)."""

    def call(self, op, args):
        raise NotImplementedError

    def open_connection(self, host, port):
        """A TCP connection for the add-on, opened by EVLC: the number of the descriptor of a connected socket. Raises OSError when there is none."""
        raise OSError("this host has no network")


class NullHost(Host):
    """No EVLC behind it (the shim imported on its own): every dialog is cancelled, everything else is ignored."""

    def call(self, op, args):
        if op == "dialog":
            return {"result": None}
        if op == "progress":
            return {"canceled": False}
        return None


class UnsupportedFeature(Exception):
    """The add-on uses a part of Kodi that the engine does not have (custom windows, DRM, ...)."""


# EVLC: a lone surrogate (half of an emoji, which only a broken add-on can make) cannot be written as UTF-8 and would break the whole result
_LONE_SURROGATE = re.compile("[\ud800-\udfff]")


def text_of(v):
    if v is None:
        return ""
    if isinstance(v, (bytes, bytearray)):
        return bytes(v).decode("utf-8", "replace")
    s = str(v)
    if _LONE_SURROGATE.search(s):
        s = s.encode("utf-16", "surrogatepass").decode("utf-16", "replace")
    return s


def to_int(v, default=0):
    try:
        return int(float(v))
    except (TypeError, ValueError):
        return default


_current = None
WINDOW_PROPERTIES = {}   # window id -> {name: value}. Kodi keeps these for the whole session; add-ons use them to talk to each other


def current():
    global _current
    if _current is None:
        _current = Context(NullHost(), {"addon": "", "addons": {}})
    return _current


def set_current(ctx):
    global _current
    _current = ctx


class Context:
    """Everything one run of an add-on knows: who it is, what it may reach, and what it has produced so far."""

    def __init__(self, host, request):
        self.host = host
        self.main_id = text_of(request.get("addon"))
        self.addons = request.get("addons") or {}
        self.handle = to_int(request.get("handle"), 1)
        self.roots = request.get("roots") or {}
        self.settings = {}
        for aid, a in self.addons.items():
            self.settings[aid] = {text_of(k): text_of(v) for k, v in (a.get("settings") or {}).items()}
        self.items = []
        self.sort = []
        self.content = "files"
        self.category = ""
        self.succeeded = True
        self.cache = False
        self.finished = False
        self.resolved = None
        self.error = None          # (message, detail)
        self.logs = []
        self.aborted = False
        # EVLC: the windows of the add-on (see evlc_kodi.windows) and the notifications that xbmc.Monitor classes get while the add-on waits
        self.main_thread = threading.get_ident()
        self.windows = []
        self.pump_depth = 0
        self.notifications = []

    # ---- what the add-on says to the log
    def log(self, level, message):
        if len(self.logs) < MAX_LOG:
            self.logs.append([to_int(level), text_of(message)[:2000]])

    # ---- calls to EVLC
    def ask(self, kind, heading="", text="", options=None, default="", hidden=False, input_type=None):
        """A dialog: the IR dialog message goes to EVLC, the answer ({"result": ...}) comes back. None means cancelled."""
        message = {"v": IR_VERSION, "kind": "dialog", "type": kind, "heading": text_of(heading), "text": text_of(text)}
        if options:
            message["options"] = [text_of(o) for o in options]
        if default not in ("", None):
            message["default"] = text_of(default)
        if hidden:
            message["hidden"] = True
        if input_type:
            message["inputType"] = input_type
        answer = self.host.call("dialog", {"addon": self.main_id, "message": message})
        return answer.get("result") if isinstance(answer, dict) else None

    # ---- settings
    def get_setting(self, addon_id, key):
        return self.settings.get(addon_id, {}).get(text_of(key), "")

    def set_setting(self, addon_id, key, value):
        if addon_id != self.main_id:
            self.log(2, "setSetting for another add-on (" + addon_id + ") is not allowed")
            return False
        if isinstance(value, bool):
            value = "true" if value else "false"
        value = text_of(value)
        self.settings.setdefault(addon_id, {})[text_of(key)] = value
        self.host.call("setting_set", {"addon": addon_id, "key": text_of(key), "value": value})
        return True

    # ---- the items of a listing
    def add_item(self, url, li, is_folder):
        if len(self.items) >= MAX_ITEMS:
            if len(self.items) == MAX_ITEMS:
                self.log(2, "listing cut: more than %d items" % MAX_ITEMS)
                self.items.append(None)
            return False
        self.items.append((text_of(url), li, bool(is_folder)))
        return True

    # ---- the messages that leave the engine
    def message(self):
        """The one IR message of this run: a resolved stream, a listing, or an error."""
        if self.resolved is not None:
            return self.resolved
        if self.finished or (self.items and self.error is None):
            return self.listing_message()
        if self.error is not None:
            return error_message(self.error[0], self.error[1])
        return error_message("The add-on did not return anything.", "It ended without a list of items and without a stream to play.")

    def listing_message(self):
        items = [item_message(self, u, li, f) for (u, li, f) in (i for i in self.items if i is not None)]
        m = {"v": IR_VERSION, "kind": "listing", "content": self.content, "succeeded": bool(self.succeeded), "cache": bool(self.cache), "items": items}
        if self.sort:
            m["sort"] = list(self.sort)
        return m


def error_message(message, detail=""):
    return {"v": IR_VERSION, "kind": "error", "message": text_of(message)[:1000], "detail": text_of(detail)[:8000]}


# ---------------------------------------------------------------- paths (special://, files of the add-on, its data folder)

def _inside(child, root):
    root = root.rstrip(os.sep)
    return child == root or child.startswith(root + os.sep)


def _join(root, rel):
    if not root:
        raise PermissionError("this folder is not available to the add-on")
    parts = [p for p in rel.strip("/").split("/") if p]
    return os.path.join(root, *parts) if parts else root


def _addon_dir(ctx, sub, key):
    aid, _, rel = sub.strip("/").partition("/")
    a = ctx.addons.get(aid)
    if not a or not a.get(key):
        raise PermissionError("unknown add-on " + aid[:60])
    return _join(a[key], rel)


def addons_root(ctx):
    """EVLC: the folder that holds the add-ons (special://home/addons/): the parent of the folder of the add-on that runs."""
    path = (ctx.addons.get(ctx.main_id) or {}).get("path")
    if not path:
        raise PermissionError("this folder is not available to the add-on")
    return os.path.dirname(path.rstrip(os.sep))


def is_addons_root(ctx, real):
    try:
        return real == os.path.realpath(addons_root(ctx))
    except PermissionError:
        return False


def translate(ctx, path):
    """A Kodi path (special://...) or a plain path as a real path, before the permission check. Raises PermissionError."""
    p = text_of(path)
    if not p.startswith("special://"):
        return p
    head, _, tail = p[len("special://"):].partition("/")
    head = head.lower()
    if head == "home":
        if tail == "addons" or tail.startswith("addons/"):
            if not tail[len("addons"):].strip("/"):
                return addons_root(ctx)    # EVLC: the folder of all add-ons itself (Otaku asks for it as the first thing it does)
            return _addon_dir(ctx, tail[len("addons"):], "path")
        return _join(ctx.roots.get("home"), tail)
    if head in ("profile", "masterprofile", "userdata"):
        if tail == "addon_data" or tail.startswith("addon_data/"):
            return _addon_dir(ctx, tail[len("addon_data"):], "profile")
        return _join(ctx.roots.get("home"), "userdata/" + tail)
    if head == "temp":
        return _join(ctx.roots.get("temp"), tail)
    if head in ("logpath", "database", "thumbnails", "recordings", "screenshots", "musicplaylists", "videoplaylists", "subtitles", "cdrips"):
        return _join(ctx.roots.get("home"), head + "/" + tail)
    if head in ("xbmc", "xbmcbin", "xbmcbinaddons", "skin"):
        return _join(ctx.roots.get("home"), "system/" + head + "/" + tail)
    raise PermissionError("unknown Kodi folder " + p[:80])


def allowed_path(ctx, path, write=False):
    """The real path, when the add-on may read (or write) it; PermissionError otherwise. The add-on may write in its own data folder, in
    the temporary folder and in its home folder; it may read its own files and those of the add-ons it works with."""
    real = os.path.realpath(translate(ctx, path))
    own = ctx.addons.get(ctx.main_id) or {}
    for root in (ctx.roots.get("home"), ctx.roots.get("temp"), own.get("profile")):
        if root and _inside(real, os.path.realpath(root)):
            return real
    if not write:
        for a in ctx.addons.values():
            for root in (a.get("path"), a.get("profile")):
                if root and _inside(real, os.path.realpath(root)):
                    return real
        if is_addons_root(ctx, real):
            return real    # EVLC: the folder of the add-ons itself may be looked at (xbmcvfs.listdir shows only the add-ons of this run), never changed
    raise PermissionError(("writing" if write else "reading") + " is not allowed: " + text_of(path)[:120])


# ---------------------------------------------------------------- IR messages

def art_url(ctx, value):
    """A picture address the app accepts: http(s), or a file inside an add-on as addon://<id>/<file>. Anything else is dropped."""
    v = text_of(value).strip()
    if not v:
        return None
    if v[:7].lower() == "http://" or v[:8].lower() == "https://":
        return v.split("|")[0]
    try:
        if v.startswith("special://"):
            real = os.path.realpath(translate(ctx, v))
        elif os.path.isabs(v):
            real = os.path.realpath(v)
        else:
            return None
    except PermissionError:
        return None
    for aid, a in ctx.addons.items():
        base = a.get("path")
        if base:
            base = os.path.realpath(base)
            if _inside(real, base) and real != base:
                rel = os.path.relpath(real, base).replace(os.sep, "/")
                return "addon://" + aid + "/" + urllib.parse.quote(rel, safe="/")
    return None


def split_pipe(url):
    """Kodi's url|Header=Value&Other=Value: the address and the headers."""
    base, sep, tail = text_of(url).partition("|")
    headers = {}
    if sep:
        for pair in tail.split("&"):
            k, eq, v = pair.partition("=")
            k = k.strip()
            if k and eq:
                headers[k] = urllib.parse.unquote(v)
    return base, headers


def _seconds(v):
    if v is None or v == "":
        return 0
    if isinstance(v, (int, float)):
        return max(0, int(v))
    s = text_of(v).strip()
    if ":" in s:
        total = 0
        for part in s.split(":"):
            total = total * 60 + to_int(part)
        return max(0, total)
    return max(0, to_int(s))


_DATE = re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$")


def info_message(info):
    out = {}
    title = info.get("title") or info.get("originaltitle")
    if title:
        out["title"] = text_of(title)
    plot = info.get("plot") or info.get("plotoutline")
    if plot:
        out["plot"] = text_of(plot)
    year = to_int(info.get("year"))
    if year > 0:
        out["year"] = year
    duration = _seconds(info.get("duration"))
    if duration > 0:
        out["duration"] = duration
    genre = info.get("genre")
    if isinstance(genre, (list, tuple)):
        genre = ", ".join(text_of(g) for g in genre)
    if genre:
        out["genre"] = text_of(genre)
    media = text_of(info.get("mediatype")).lower()
    if media in MEDIA_TYPES:
        out["mediatype"] = media
    for key in ("season", "episode"):
        n = to_int(info.get(key), -1)
        if n >= 0:
            out[key] = n
    try:
        rating = float(info.get("rating"))
        if 0.0 <= rating <= 10.0:
            out["rating"] = rating
    except (TypeError, ValueError):
        pass
    for key in ("premiered", "aired"):
        d = text_of(info.get(key))[:10]
        if _DATE.match(d):
            out["premiered"] = d
            break
    if info.get("tvshowtitle"):
        out["showtitle"] = text_of(info.get("tvshowtitle"))
    return out


_PLUGIN_URL = re.compile(r"plugin://[^\"']*")


def context_path(builtin):
    """The plugin:// address inside a Kodi context menu command (RunPlugin(...), Container.Update(...), ActivateWindow(...)), or None."""
    m = _PLUGIN_URL.search(text_of(builtin))
    if not m:
        return None
    url = m.group(0)
    url = re.sub(r"\)\s*$", "", url)
    url = re.sub(r",\s*(return|replace|true|false|0|1)\s*\)?\s*$", "", url, flags=re.I)
    return url.strip() or None


def item_message(ctx, url, li, is_folder):
    props = dict(getattr(li, "_props", {}) or {})
    playable = not is_folder and text_of(props.get("IsPlayable", "true")).lower() != "false"
    m = {"label": text_of(li.getLabel()), "path": text_of(url), "folder": bool(is_folder), "playable": bool(playable)}
    label2 = text_of(li.getLabel2())
    if label2:
        m["label2"] = label2
    art = {}
    for k, v in (getattr(li, "_art", {}) or {}).items():
        if k in ART_KEYS:
            u = art_url(ctx, v)
            if u:
                art[k] = u
    if art:
        m["art"] = art
    info = info_message(getattr(li, "_info", {}) or {})
    if info:
        m["info"] = info
    menu = []
    for label, builtin in (getattr(li, "_context", []) or []):
        p = context_path(builtin)
        if p and text_of(label).strip():
            menu.append({"label": text_of(label), "path": p})
    if menu:
        m["context"] = menu
    keep = {k: text_of(v) for k, v in props.items() if k != "IsPlayable" and not k.lower().startswith("inputstream")}
    if keep:
        m["props"] = keep
    return m


def resolve_message(ctx, url, li, succeeded=True):
    if not succeeded:
        return {"v": IR_VERSION, "kind": "resolve", "succeeded": False, "message": "The add-on could not find a stream to play."}
    base, headers = split_pipe(url if url else (li.getPath() if li is not None else ""))
    m = {"v": IR_VERSION, "kind": "resolve", "succeeded": True, "url": base}
    if headers:
        m["headers"] = headers
    subs = []
    for s in (getattr(li, "_subtitles", []) or []):
        u = art_url(ctx, s)
        if u:
            subs.append(u)
    if subs:
        m["subtitles"] = subs
    title = ""
    if li is not None:
        title = text_of(li.getLabel()) or text_of((getattr(li, "_info", {}) or {}).get("title"))
    if title:
        m["title"] = title
    return m


def notify(ctx, method, data="{}"):
    """A notification for the xbmc.Monitor classes of the add-on: they get it while the add-on waits (xbmc.sleep, waitForAbort)."""
    if len(ctx.notifications) < 50:
        ctx.notifications.append(("xbmc", text_of(method), text_of(data)))


def playback_started(ctx):
    """The stream goes to EVLC's player when the run is over. The add-on is told what Kodi tells it when its player has started, so that it
    does not wait for a player that is not in this process."""
    data = '{"item":{"type":"video"},"player":{"playerid":1,"speed":1}}'
    notify(ctx, "Player.OnPlay", data)
    notify(ctx, "Player.OnAVStart", data)


def play(ctx, url, li):
    """xbmc.Player().play(...) and setResolvedUrl both end here: the first stream the add-on names is the one that is played."""
    if ctx.resolved is None:
        ctx.resolved = resolve_message(ctx, url, li, True)
        ctx.finished = True
        playback_started(ctx)
