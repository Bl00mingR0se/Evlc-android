# EVLC: add-on engine, Kodi shim: the xbmc module. What an add-on can reach here is what the engine decides to give it.
import json
import re
import threading
import time
import weakref

from evlc_kodi import core, windows

LOGDEBUG = 0
LOGINFO = 1
LOGWARNING = 2
LOGERROR = 3
LOGFATAL = 4
LOGNONE = 5
LOGNOTICE = 1          # gone since Kodi 19; old add-ons still read it

PLAYLIST_MUSIC = 0
PLAYLIST_VIDEO = 1
PLAYER_CORE_AUTO = 0
PLAYER_CORE_DVDPLAYER = 1
PLAYER_CORE_PAPLAYER = 2
ENGLISH_NAME = 0
ISO_639_1 = 1
ISO_639_2 = 2
DRIVE_NOT_READY = 1
DRIVE_CLOSED_OK = 2
DRIVE_OPEN = 3
DRIVE_CLOSED_NO_MEDIA = 4
DRIVE_NONE = 0
TRAY_OPEN = 16
TRAY_CLOSED_NO_MEDIA = 64
TRAY_CLOSED_MEDIA_PRESENT = 96
SERVER_WEBSERVER = 1
SERVER_AIRPLAYSERVER = 2
SERVER_JSONRPCSERVER = 3
SERVER_UPNPRENDERER = 4
SERVER_UPNPSERVER = 5
SERVER_EVENTSERVER = 6
SERVER_ZEROCONF = 7


def log(msg, level=LOGDEBUG):
    core.current().log(level, msg)


_MONITORS = weakref.WeakSet()


def _deliver(ctx):
    """The notifications that the add-on has not seen yet go to its xbmc.Monitor classes, in the thread of the add-on (as in Kodi)."""
    if not ctx.notifications or threading.get_ident() != ctx.main_thread:
        return
    while ctx.notifications:
        sender, method, data = ctx.notifications.pop(0)
        for m in list(_MONITORS):
            try:
                m.onNotification(sender, method, data)
            except core.UnsupportedFeature:
                raise
            except Exception as e:  # the add-on's own error
                ctx.log(3, "error in onNotification: " + type(e).__name__ + ": " + core.text_of(e)[:300])


def _wait(ctx, seconds, step_max, stop_on_abort):
    """Waits. While a window is open the wait is a call to the app, which holds it until the person does something or the time is up:
    what the person did runs the callbacks of the add-on (onAction, onClick). Notifications for xbmc.Monitor are delivered here too."""
    end = time.monotonic() + seconds
    while True:
        _deliver(ctx)
        left = end - time.monotonic()
        if left <= 0 or (stop_on_abort and ctx.aborted):
            return
        if not ctx.windows and not ctx.notifications and not stop_on_abort:
            time.sleep(left)
            return
        step = min(left, step_max)
        started = time.monotonic()
        if not windows.pump(ctx, int(step * 1000)):
            spent = time.monotonic() - started
            if spent < step:
                time.sleep(step - spent)


def sleep(timemillis):
    _wait(core.current(), max(0, core.to_int(timemillis)) / 1000.0, windows.SYNC_WAIT_MS / 1000.0, False)


_BUILTIN = re.compile(r"^\s*([A-Za-z.]+)\s*(?:\((.*)\))?\s*$", re.S)
_WINDOWS = {"home": 10000, "video": 10025, "videos": 10025, "music": 10502, "pictures": 10002, "programs": 10001, "settings": 10004}


def _window_id(w):
    w = core.text_of(w).strip().strip('"').lower()
    return _WINDOWS.get(w, core.to_int(w, -1) if w.lstrip("-").isdigit() else w)


def executebuiltin(function, wait=False):
    ctx = core.current()
    m = _BUILTIN.match(core.text_of(function))
    name = (m.group(1) if m else "").lower()
    arg = m.group(2) if m and m.group(2) is not None else ""
    parts = [p.strip().strip('"').strip("'") for p in arg.split(",")]
    if name == "notification":
        ctx.ask("notification", heading=parts[0], text=parts[1] if len(parts) > 1 else "")
    elif name == "playmedia":
        core.play(ctx, parts[0], None)
    elif name == "setproperty" and parts and parts[0]:
        w = _window_id(parts[2]) if len(parts) > 2 else 10000
        core.WINDOW_PROPERTIES.setdefault(w, {})[parts[0]] = parts[1] if len(parts) > 1 else ""
    elif name == "clearproperty" and parts and parts[0]:
        w = _window_id(parts[1]) if len(parts) > 1 else 10000
        core.WINDOW_PROPERTIES.get(w, {}).pop(parts[0], None)
    else:
        # EVLC decides what a built-in command does (most do nothing: there is no Kodi window to act on)
        ctx.host.call("builtin", {"addon": ctx.main_id, "name": name, "arg": arg})
        ctx.log(LOGDEBUG, "built-in command passed on: " + name)


def executeJSONRPC(jsonrpccommand):
    rid = None
    try:
        req = json.loads(core.text_of(jsonrpccommand))
        if isinstance(req, dict):
            rid = req.get("id")
            if req.get("method") == "Addons.GetAddonDetails":
                params = req.get("params") or {}
                aid = core.text_of(params.get("addonid", ""))
                if aid.lower() == "inputstream.adaptive":
                    return json.dumps({
                        "jsonrpc": "2.0",
                        "id": rid,
                        "result": {"addon": {"addonid": "inputstream.adaptive", "enabled": True, "version": "20.3.18"}},
                    })
    except ValueError:
        pass
    return json.dumps({"jsonrpc": "2.0", "error": {"code": -32601, "message": "Method not found."}, "id": rid})

_INFO_LABELS = {
    "system.buildversion": "20.5.0 (20.5.0) Git:EVLC",
    "system.buildversionshort": "20.5",
    "system.buildversioncode": "20.5.0",
    "system.friendlyname": "EVLC",
    "system.language": "English",
    "system.platform.android": "true",
}


def getInfoLabel(cLine):
    key = core.text_of(cLine).strip().lower()
    if key == "container.pluginname":
        return core.current().main_id   # EVLC: an add-on that runs here runs as a plugin, not from a widget
    return _INFO_LABELS.get(key, "")


_COND_ADDON = re.compile(r"^system\.(hasaddon|addonisenabled|hasaddonsetting)\(\s*[\"']?([^\"')]+)[\"']?\s*\)$", re.I)
_COND_TRUE = ("system.platform.android", "system.platform.linux", "system.platform.unix", "!system.platform.windows")
_BUILTIN_ADDONS = ("inputstream.adaptive",)


def getCondVisibility(condition):
    c = core.text_of(condition).strip()
    if c.lower() in _COND_TRUE:
        return True
    m = _COND_ADDON.match(c)
    if m:
        return m.group(2) in core.current().addons or m.group(2).lower() in _BUILTIN_ADDONS
    return False


def getLocalizedString(id):
    return ""


_REGION = {"dateshort": "%Y-%m-%d", "datelong": "%A, %d %B %Y", "time": "%H:%M:%S", "meridiem": "AM/PM", "tempunit": "C", "speedunit": "km/h",
           "timezone": "UTC", "timelong": "%H:%M:%S", "dateshortlong": "%d %b %Y"}


def getRegion(id):
    return _REGION.get(core.text_of(id).lower(), "")


_LANGS = [("English", "en", "eng"), ("Spanish", "es", "spa"), ("French", "fr", "fre"), ("German", "de", "ger"), ("Italian", "it", "ita"),
          ("Portuguese", "pt", "por"), ("Russian", "ru", "rus"), ("Japanese", "ja", "jpn"), ("Korean", "ko", "kor"), ("Chinese", "zh", "chi"),
          ("Arabic", "ar", "ara"), ("Dutch", "nl", "dut"), ("Polish", "pl", "pol"), ("Turkish", "tr", "tur"), ("Swedish", "sv", "swe"),
          ("Danish", "da", "dan"), ("Norwegian", "no", "nor"), ("Finnish", "fi", "fin"), ("Greek", "el", "gre"), ("Hebrew", "he", "heb"),
          ("Hindi", "hi", "hin"), ("Indonesian", "id", "ind"), ("Thai", "th", "tha"), ("Vietnamese", "vi", "vie"), ("Czech", "cs", "cze"),
          ("Hungarian", "hu", "hun"), ("Romanian", "ro", "rum"), ("Ukrainian", "uk", "ukr"), ("Bulgarian", "bg", "bul"), ("Croatian", "hr", "hrv")]


def convertLanguage(language, format):
    key = core.text_of(language).strip().lower()
    for row in _LANGS:
        if key in (row[0].lower(), row[1], row[2]):
            return row[core.to_int(format, 0) if 0 <= core.to_int(format, 0) <= 2 else 0]
    return ""


def getLanguage(format=ENGLISH_NAME, region=False):
    return ("English", "en", "eng")[format if format in (0, 1, 2) else 0]


_MEDIA = {"video": ".mkv|.mp4|.avi|.mov|.wmv|.flv|.webm|.ts|.m2ts|.mpg|.mpeg|.m4v|.3gp|.ogv|.m3u8",
          "music": ".mp3|.flac|.m4a|.aac|.ogg|.opus|.wav|.wma|.mka",
          "picture": ".jpg|.jpeg|.png|.gif|.bmp|.webp",
          "subtitle": ".srt|.ass|.ssa|.sub|.vtt|.smi"}


def getSupportedMedia(media):
    return _MEDIA.get(core.text_of(media).lower(), "")


def getIPAddress():
    return ""


def getSkinDir():
    return "skin.evlc"


def getFreeMem():
    return 1024


def getCacheThumbName(path):
    return ""


def makeLegalFilename(filename, fatX=True):
    return re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", core.text_of(filename))


def validatePath(path):
    return core.text_of(path)


def skinHasImage(image):
    return False


def getUserAgent():
    return "EVLC"


class Monitor:
    def __new__(cls, *args, **kwargs):
        obj = object.__new__(cls)
        _MONITORS.add(obj)   # EVLC: even a class that does not call Monitor.__init__ gets the notifications
        return obj

    def __init__(self, *args, **kwargs):
        pass

    def abortRequested(self):
        return core.current().aborted

    def waitForAbort(self, timeout=0):
        """Waits at most the time given and says whether the run was asked to stop. A negative time (wait for ever) waits 30 s: a run
        that never ends is stopped by the engine's watchdog anyway."""
        ctx = core.current()
        t = float(timeout or 0)
        _wait(ctx, 30.0 if t < 0 else t, 0.25, True)
        return ctx.aborted

    def onSettingsChanged(self):
        pass

    def onNotification(self, sender, method, data):
        pass

    def onScreensaverActivated(self):
        pass

    def onScreensaverDeactivated(self):
        pass

    def onCleanStarted(self, library=""):
        pass

    def onCleanFinished(self, library=""):
        pass

    def onScanStarted(self, library=""):
        pass

    def onScanFinished(self, library=""):
        pass

    def onDPMSActivated(self):
        pass

    def onDPMSDeactivated(self):
        pass


class Player:
    """There is no player of Kodi: play() hands the stream to the app, which plays it with libvlc."""

    def __init__(self, *args, **kwargs):
        pass

    def play(self, item="", listitem=None, windowed=False, startpos=-1):
        ctx = core.current()
        url, li = "", listitem
        if isinstance(item, PlayList):
            url, li = item._first()
        elif isinstance(item, str) and item:
            url = item
        elif item is not None and hasattr(item, "getPath"):
            li = item
        core.play(ctx, url, li)

    def stop(self):
        pass

    def pause(self):
        pass

    def playnext(self):
        pass

    def playprevious(self):
        pass

    def playselected(self, selected):
        pass

    def isPlaying(self):
        return False

    def isPlayingAudio(self):
        return False

    def isPlayingVideo(self):
        return False

    def isPlayingRDS(self):
        return False

    def getPlayingFile(self):
        raise RuntimeError("Kodi is not playing any media file")

    def getTime(self):
        return 0.0

    def getTotalTime(self):
        return 0.0

    def seekTime(self, seekTime):
        pass

    def setSubtitles(self, subtitleFile):
        pass

    def showSubtitles(self, visible):
        pass

    def getSubtitles(self):
        return ""

    def getAvailableSubtitleStreams(self):
        return []

    def getAvailableAudioStreams(self):
        return []

    def setAudioStream(self, iStream):
        pass

    def setSubtitleStream(self, iStream):
        pass

    def onPlayBackStarted(self):
        pass

    def onPlayBackEnded(self):
        pass

    def onPlayBackStopped(self):
        pass

    def onPlayBackPaused(self):
        pass

    def onPlayBackResumed(self):
        pass

    def onPlayBackError(self):
        pass

    def onAVStarted(self):
        pass


class PlayList:
    def __init__(self, playList=PLAYLIST_VIDEO):
        self._type = playList
        self._items = []

    def add(self, url, listitem=None, index=-1):
        entry = (core.text_of(url), listitem)
        if index is None or index < 0 or index >= len(self._items):
            self._items.append(entry)
        else:
            self._items.insert(index, entry)

    def load(self, filename):
        return False

    def remove(self, filename):
        self._items = [e for e in self._items if e[0] != filename]

    def clear(self):
        self._items = []

    def size(self):
        return len(self._items)

    def shuffle(self):
        pass

    def unshuffle(self):
        pass

    def getposition(self):
        return 0

    def getPlayListId(self):
        return self._type

    def __len__(self):
        return len(self._items)

    def __getitem__(self, i):
        return self._items[i][1]

    def _first(self):
        return self._items[0] if self._items else ("", None)


class Keyboard:
    def __init__(self, line="", heading="", hidden=False):
        self._text = core.text_of(line)
        self._heading = core.text_of(heading)
        self._hidden = bool(hidden)
        self._ok = False

    def doModal(self, autoclose=0):
        a = core.current().ask("input", heading=self._heading, default=self._text, hidden=self._hidden,
                               input_type="password" if self._hidden else "alphanum")
        self._ok = isinstance(a, str)
        if self._ok:
            self._text = a

    def setDefault(self, line=""):
        self._text = core.text_of(line)

    def setHiddenInput(self, hidden=True):
        self._hidden = bool(hidden)

    def setHeading(self, heading):
        self._heading = core.text_of(heading)

    def getText(self):
        return self._text

    def isConfirmed(self):
        return self._ok


class Actor:
    def __init__(self, name="", role="", order=-1, thumbnail=""):
        self._name, self._role, self._order, self._thumb = name, role, order, thumbnail

    def getName(self):
        return self._name

    def getRole(self):
        return self._role

    def getOrder(self):
        return self._order

    def getThumbnail(self):
        return self._thumb

    def setName(self, name):
        self._name = name

    def setRole(self, role):
        self._role = role

    def setOrder(self, order):
        self._order = order

    def setThumbnail(self, thumbnail):
        self._thumb = thumbnail


_VIDEO_TAG = {
    "Title": "title", "OriginalTitle": "originaltitle", "SortTitle": "sorttitle", "Plot": "plot", "PlotOutline": "plotoutline",
    "TagLine": "tagline", "Year": "year", "Duration": "duration", "MediaType": "mediatype", "Season": "season", "Episode": "episode",
    "Premiered": "premiered", "FirstAired": "aired", "TvShowTitle": "tvshowtitle", "TvShowStatus": "status", "Playcount": "playcount",
    "IMDBNumber": "imdbnumber", "Mpaa": "mpaa", "Trailer": "trailer", "DateAdded": "dateadded", "LastPlayed": "lastplayed",
    "Genres": "genre", "Studios": "studio", "Countries": "country", "Directors": "director", "Writers": "writer", "Tags": "tag",
    "Path": "path", "FilenameAndPath": "filenameandpath", "Album": "album", "Artists": "artist", "Set": "set", "SetId": "setid",
    "DbId": "dbid", "Votes": "votes", "Overlay": "overlay", "Top250": "top250", "ProductionCode": "code", "Genre": "genre",
}
_MUSIC_TAG = {
    "Title": "title", "Artist": "artist", "Album": "album", "AlbumArtist": "albumartist", "Genre": "genre", "Year": "year",
    "Duration": "duration", "TrackNumber": "tracknumber", "DiscNumber": "discnumber", "Lyrics": "lyrics", "Comment": "comment",
    "Rating": "rating", "Playcount": "playcount", "MediaType": "mediatype",
}


def _install_tag_methods(cls, table):
    for name, key in table.items():
        def setter(self, value, *args, _key=key, **kwargs):
            self._d[_key] = value

        def getter(self, _key=key):
            return self._d.get(_key, "")
        setattr(cls, "set" + name, setter)
        setattr(cls, "get" + name, getter)


class InfoTagVideo:
    """What an add-on says about a video (ListItem.getVideoInfoTag()). Written into the same dictionary as ListItem.setInfo."""

    def __init__(self, store=None):
        self._d = store if store is not None else {}

    def setRating(self, rating, votes=0, type="", isdefault=False):
        self._d["rating"] = rating

    def getRating(self):
        return core.to_int(self._d.get("rating"), 0)

    def setCast(self, actors):
        self._d["cast"] = list(actors or [])

    def setResumePoint(self, time, total=0.0):
        self._d["resumetime"] = time
        self._d["totaltime"] = total

    def setUniqueIDs(self, values, defaultuniqueid=""):
        self._d["uniqueids"] = dict(values or {})

    def setUniqueID(self, uniqueid, type="", isdefault=False):
        self._d.setdefault("uniqueids", {})[type] = uniqueid

    def addSeason(self, number, name=""):
        pass

    def addAvailableArtwork(self, url, arttype="", preview="", referrer="", cache="", post=False, isgate=False, season=-1):
        pass

    def addVideoStream(self, stream):
        pass

    def addAudioStream(self, stream):
        pass

    def addSubtitleStream(self, stream):
        pass


class InfoTagMusic:
    def __init__(self, store=None):
        self._d = store if store is not None else {}


_install_tag_methods(InfoTagVideo, _VIDEO_TAG)
_install_tag_methods(InfoTagMusic, _MUSIC_TAG)


class VideoStreamDetail:
    def __init__(self, width=0, height=0, aspect=0.0, duration=0, codec="", stereoMode="", language="", hdrType=""):
        self.width, self.height, self.aspect, self.duration, self.codec = width, height, aspect, duration, codec


class AudioStreamDetail:
    def __init__(self, channels=-1, codec="", language=""):
        self.channels, self.codec, self.language = channels, codec, language


class SubtitleStreamDetail:
    def __init__(self, language=""):
        self.language = language
