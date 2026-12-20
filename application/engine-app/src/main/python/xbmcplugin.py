# EVLC: add-on engine, Kodi shim: the xbmcplugin module. An add-on builds a list of items or names a stream; both are collected as
# plain data (see evlc_kodi.core) and leave the engine as one IR message when the run ends.
from evlc_kodi import core

# name, IR sort name (None: the app has no such sort)
_SORTS = [
    ("SORT_METHOD_NONE", "none"), ("SORT_METHOD_LABEL", "label"), ("SORT_METHOD_LABEL_IGNORE_THE", "label_ignore_the"),
    ("SORT_METHOD_DATE", "date"), ("SORT_METHOD_SIZE", "size"), ("SORT_METHOD_FILE", "file"), ("SORT_METHOD_DRIVE_TYPE", None),
    ("SORT_METHOD_TRACKNUM", None), ("SORT_METHOD_DURATION", "duration"), ("SORT_METHOD_TITLE", "title"),
    ("SORT_METHOD_TITLE_IGNORE_THE", "title_ignore_the"), ("SORT_METHOD_ARTIST", None), ("SORT_METHOD_ARTIST_IGNORE_THE", None),
    ("SORT_METHOD_ALBUM", None), ("SORT_METHOD_ALBUM_IGNORE_THE", None), ("SORT_METHOD_GENRE", "genre"), ("SORT_METHOD_COUNTRY", None),
    ("SORT_METHOD_VIDEO_YEAR", "video_year"), ("SORT_METHOD_YEAR", "year"), ("SORT_METHOD_VIDEO_RATING", "video_rating"),
    ("SORT_METHOD_VIDEO_USER_RATING", "rating"), ("SORT_METHOD_DATEADDED", "date"), ("SORT_METHOD_PROGRAM_COUNT", None),
    ("SORT_METHOD_PLAYLIST_ORDER", "playlist_order"), ("SORT_METHOD_EPISODE", "episode"), ("SORT_METHOD_VIDEO_TITLE", "video_title"),
    ("SORT_METHOD_VIDEO_SORT_TITLE", "video_sort_title"), ("SORT_METHOD_VIDEO_SORT_TITLE_IGNORE_THE", "video_sort_title"),
    ("SORT_METHOD_PRODUCTIONCODE", None), ("SORT_METHOD_SONG_RATING", None), ("SORT_METHOD_SONG_USER_RATING", None),
    ("SORT_METHOD_MPAA_RATING", None), ("SORT_METHOD_VIDEO_RUNTIME", "video_runtime"), ("SORT_METHOD_STUDIO", None),
    ("SORT_METHOD_STUDIO_IGNORE_THE", None), ("SORT_METHOD_UNSORTED", "unsorted"), ("SORT_METHOD_BITRATE", None),
    ("SORT_METHOD_LISTENERS", None), ("SORT_METHOD_PLAYCOUNT", None), ("SORT_METHOD_LASTPLAYED", None), ("SORT_METHOD_CHANNEL", None),
    ("SORT_METHOD_DATE_TAKEN", None), ("SORT_METHOD_VIDEO_ORIGINAL_TITLE", None), ("SORT_METHOD_VIDEO_ORIGINAL_TITLE_IGNORE_THE", None),
]
_SORT_NAMES = {}
for _n, (_name, _ir) in enumerate(_SORTS):
    globals()[_name] = _n
    _SORT_NAMES[_n] = _ir


def addDirectoryItem(handle, url, listitem, isFolder=False, totalItems=0):
    return core.current().add_item(url, listitem, isFolder)


def addDirectoryItems(handle, items, totalItems=0):
    ctx = core.current()
    ok = True
    for entry in items:
        url, li = entry[0], entry[1]
        folder = bool(entry[2]) if len(entry) > 2 else False
        ok = ctx.add_item(url, li, folder) and ok
    return ok


def endOfDirectory(handle, succeeded=True, updateListing=False, cacheToDisc=True):
    ctx = core.current()
    ctx.succeeded = bool(succeeded)
    ctx.cache = bool(cacheToDisc)
    ctx.finished = True


def setResolvedUrl(handle, succeeded, listitem):
    ctx = core.current()
    if ctx.resolved is None:
        ctx.resolved = core.resolve_message(ctx, "", listitem, bool(succeeded))
        ctx.finished = True


def setContent(handle, content):
    ctx = core.current()
    c = core.text_of(content).lower()
    ctx.content = c if c in ("files", "songs", "artists", "albums", "movies", "tvshows", "seasons", "episodes", "musicvideos", "videos", "images", "games") else "files"


def addSortMethod(handle, sortMethod, label2Mask=""):
    ctx = core.current()
    name = _SORT_NAMES.get(core.to_int(sortMethod, -1))
    if name and name not in ctx.sort:
        ctx.sort.append(name)


def setPluginCategory(handle, category):
    core.current().category = core.text_of(category)


def setPluginFanart(handle, image=None, color1=None, color2=None, color3=None):
    pass


def setProperty(handle, key, value):
    pass


def getSetting(handle, id):
    ctx = core.current()
    return ctx.get_setting(ctx.main_id, id)


def setSetting(handle, id, value):
    ctx = core.current()
    ctx.set_setting(ctx.main_id, id, value)
