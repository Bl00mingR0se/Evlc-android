# EVLC demo add-on. Written for the tests of the EVLC add-on engine (it is not an add-on from outside). It uses the Kodi API the way a
# real plugin add-on does: sys.argv carries the address, the answer is built with xbmcplugin, questions are asked with xbmcgui.Dialog.
import os
import sys
import urllib.parse

import xbmc
import xbmcaddon
import xbmcgui
import xbmcplugin
import xbmcvfs

handle = int(sys.argv[1])
base = sys.argv[0]
params = urllib.parse.parse_qs(sys.argv[2][1:]) if len(sys.argv) > 2 else {}
action = (params.get("action") or ["root"])[0]
addon = xbmcaddon.Addon()
xbmc.log("EVLC demo add-on: action " + action, xbmc.LOGINFO)


def link(**query):
    return base + "?" + urllib.parse.urlencode(query)


def folder(label, label2, **query):
    xbmcplugin.addDirectoryItem(handle, link(**query), xbmcgui.ListItem(label, label2), True)


def note(label, label2=""):
    """An item that only shows a line of information (it is neither a folder nor playable)."""
    item = xbmcgui.ListItem(label, label2)
    item.setProperty("IsPlayable", "false")
    xbmcplugin.addDirectoryItem(handle, link(action="none"), item, False)


if action == "root":
    xbmcplugin.setPluginCategory(handle, "EVLC demo")
    xbmcplugin.setContent(handle, "files")
    folder("1. A list with details", "art, years, ratings", action="list")
    folder("2. Ask me three questions", "yes or no, a choice, some text", action="ask")
    stream = xbmcgui.ListItem("3. A test stream", "nothing is played: EVLC only receives the address")
    stream.setProperty("IsPlayable", "true")
    xbmcplugin.addDirectoryItem(handle, link(action="play", n="0"), stream, False)
    folder("4. What can this add-on reach?", "files and folders", action="reach")
    folder("5. A progress bar", "drawn by EVLC", action="progress")
    folder("6. Make an error", "divides by zero", action="error")
    folder("7. Needs a window of its own", "not supported yet", action="window")
    folder("8. Hang for ever", "the engine has to stop me", action="hang")
    xbmcplugin.endOfDirectory(handle)

elif action == "list":
    xbmcplugin.setPluginCategory(handle, "A list with details")
    xbmcplugin.setContent(handle, "movies")
    xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_TITLE)
    xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_VIDEO_YEAR)
    for n in range(1, 9):
        item = xbmcgui.ListItem("Film number %d" % n, str(2000 + n))
        item.setArt({"thumb": "https://example.com/art/%d.png" % n, "fanart": addon.getAddonInfo("path") + "/fanart.jpg"})
        item.setInfo("video", {"title": "Film number %d" % n, "year": 2000 + n, "plot": "Line one of %d\nLine two" % n,
                               "duration": 5400 + 60 * n, "rating": 5 + n / 4.0, "mediatype": "movie", "genre": ["Demo", "Test"]})
        item.setProperty("IsPlayable", "true")
        xbmcplugin.addDirectoryItem(handle, link(action="play", n=str(n)), item, False)
    xbmcplugin.endOfDirectory(handle)

elif action == "ask":
    dialog = xbmcgui.Dialog()
    colours = ["Red", "Green", "Blue"]
    liked = dialog.yesno("EVLC demo", "Do you like this engine so far?")
    pick = dialog.select("Pick a colour", colours)
    typed = dialog.input("Type a word")
    note("You answered: " + ("yes" if liked else "no or cancelled"))
    note("You picked: " + (colours[pick] if 0 <= pick < len(colours) else "nothing"))
    note("You typed: " + (typed or "nothing"))
    xbmcplugin.endOfDirectory(handle)

elif action == "play":
    n = (params.get("n") or ["0"])[0]
    # the part after | is how Kodi add-ons give request headers: EVLC reads it into headers
    item = xbmcgui.ListItem("Test stream " + n, path="https://example.com/media/test-" + n + ".mp4|User-Agent=EVLC-demo&Referer=https%3A%2F%2Fexample.com%2F")
    item.setSubtitles(["https://example.com/media/test-" + n + ".srt"])
    xbmcplugin.setResolvedUrl(handle, True, item)

elif action == "reach":
    xbmcplugin.setPluginCategory(handle, "What can this add-on reach?")
    places = [
        ("its own folder", addon.getAddonInfo("path")),
        ("its data folder", xbmcvfs.translatePath("special://profile/addon_data/plugin.video.evlc.demo")),
        ("the phone's storage", "/sdcard"),
        ("the private folder of EVLC", "/data/user/0/io.github.bl00mingr0se.evlc.debug"),
        ("the folders of other apps", "/data/data"),
    ]
    for label, path in places:
        try:
            result = "can list %d entries" % len(os.listdir(path))
        except Exception as e:
            result = "refused (" + type(e).__name__ + ")"
        note(label, result)
    note("xbmcvfs.exists('/sdcard')", str(xbmcvfs.exists("/sdcard")))
    xbmcplugin.endOfDirectory(handle)

elif action == "progress":
    bar = xbmcgui.DialogProgress()
    bar.create("EVLC demo", "Counting to five...")
    done = 0
    for i in range(1, 6):
        xbmc.sleep(200)
        bar.update(i * 20, "Step %d of 5" % i)
        done = i
        if bar.iscanceled():
            break
    bar.close()
    note("The progress bar counted to %d" % done, "cancelled" if bar.iscanceled() else "not cancelled")
    xbmcplugin.endOfDirectory(handle)

elif action == "error":
    1 / 0

elif action == "window":
    xbmcgui.WindowXML("demo.xml", addon.getAddonInfo("path")).doModal()

elif action == "hang":
    while True:
        pass

else:
    xbmcplugin.endOfDirectory(handle, succeeded=False)
