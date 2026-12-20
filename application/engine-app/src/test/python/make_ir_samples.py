#!/usr/bin/env python3
# EVLC: add-on engine. Makes ShimSamples.kt: the messages the Kodi shim (the Python side) REALLY produces for a set of small add-ons that
# are written here, so that the Kotlin side (AddonIr, the validator the app uses) is tested against the real output of the Python side
# and the two cannot drift apart without a test failing. No add-on from outside is run.
#   python3 -I application/engine-app/src/test/python/make_ir_samples.py            writes the Kotlin file
#   python3 -I application/engine-app/src/test/python/make_ir_samples.py --check    fails when the Kotlin file is out of date
# Run with the Python of the engine (3.11 for arm32, 3.13 for arm64); the samples have to be the same with both.
import json
import os
import shutil
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", "..", "..", ".."))
OUT = os.path.join(REPO, "application", "vlc-android", "test", "org", "videolan", "vlc", "addons", "engine", "ShimSamples.kt")
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import core, runner  # noqa: E402
import xbmcplugin  # noqa: E402

ADDON = "plugin.video.test"
PRE = "import sys, xbmc, xbmcgui, xbmcplugin, xbmcaddon\nhandle = int(sys.argv[1])\naddon = xbmcaddon.Addon()\nhere = addon.getAddonInfo('path')\n"


class Recorder(core.Host):
    """EVLC as the samples need it: every dialog is recorded and answered with 'cancelled'."""

    def __init__(self):
        self.dialogs = []

    def call(self, op, args):
        if op == "dialog":
            self.dialogs.append(args["message"])
            return {"result": None}
        return None


def run(code, url="plugin://%s/" % ADDON):
    tmp = tempfile.mkdtemp(prefix="evlc-samples-")
    try:
        path = os.path.join(tmp, "addons", ADDON)
        profile = os.path.join(tmp, "data", ADDON)
        os.makedirs(path)
        os.makedirs(profile)
        os.makedirs(os.path.join(tmp, "home"))
        os.makedirs(os.path.join(tmp, "temp"))
        with open(os.path.join(path, "default.py"), "w", encoding="utf-8") as f:
            f.write(PRE + code)
        a = {"name": ADDON, "version": "1.0.0", "path": path, "profile": profile, "entry": "default.py", "settings": {},
             "strings": {}, "info": {"author": "tester"}}
        request = {"url": url, "handle": 1, "addon": ADDON, "addons": {ADDON: a},
                   "roots": {"home": os.path.join(tmp, "home"), "temp": os.path.join(tmp, "temp")}}
        host = Recorder()
        return runner.run_plugin(request, host)["ir"], host
    finally:
        shutil.rmtree(tmp, True)


def dump(obj):
    """The text the Java side hands to the app: the same call as run_plugin_json, with the keys in a fixed order."""
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def samples():
    out = []

    def add(name, code, url=None):
        ir, host = run(code, url) if url else run(code)
        if ir.get("detail"):
            # the lines that only point at the place in a line (~~~^^^) are drawn differently by Python 3.11 and 3.13: left out
            ir["detail"] = "\n".join(l for l in ir["detail"].split("\n") if l.strip(" ~^") or not l.strip())
        out.append((name, dump(ir)))
        return host

    # ---- listings
    add("listing_full", '''
xbmcplugin.setContent(handle, "tvshows")
xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_LABEL)
xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_DATE)
li = xbmcgui.ListItem("Show one", "2020")
li.setArt({"thumb": "http://example.com/t.png", "fanart": here + "/fanart.jpg", "poster": "https://example.com/p.png"})
li.setInfo("video", {"title": "Show one", "plot": "Line one\\nLine two", "year": 2020, "duration": 1500, "genre": ["Drama", "Comedy"],
                     "mediatype": "episode", "season": 2, "episode": 5, "rating": 7.5, "premiered": "2020-01-31", "tvshowtitle": "Show"})
li.setProperty("Foo", "bar")
li.addContextMenuItems([("Info", "RunPlugin(plugin://%s/?action=info)"), ("Skip", "Action(Info)")])
xbmcplugin.addDirectoryItem(handle, "plugin://%s/?action=list&id=1", li, True)
p = xbmcgui.ListItem("Episode one")
p.setProperty("IsPlayable", "true")
xbmcplugin.addDirectoryItems(handle, [("plugin://%s/?action=play", p, False)])
n = xbmcgui.ListItem("Information only")
n.setProperty("IsPlayable", "false")
xbmcplugin.addDirectoryItem(handle, "plugin://%s/?action=none", n)
xbmcplugin.endOfDirectory(handle, cacheToDisc=False)
''' % (ADDON, ADDON, ADDON, ADDON))

    keys = list(core.ART_KEYS)
    add("listing_art_keys", '''
li = xbmcgui.ListItem("All the art")
art = {}
for i, k in enumerate(%r):
    art[k] = ("https://example.com/%%s.png" %% k) if i %% 2 == 0 else (here + "/" + k + ".png")
li.setArt(art)
xbmcplugin.addDirectoryItem(handle, "plugin://%s/?a=1", li, True)
xbmcplugin.endOfDirectory(handle)
''' % (keys, ADDON))

    media = list(core.MEDIA_TYPES)
    add("listing_mediatypes", '''
for m in %r:
    li = xbmcgui.ListItem(m)
    li.setInfo("video", {"title": m, "mediatype": m})
    xbmcplugin.addDirectoryItem(handle, "plugin://%s/?m=" + m, li, True)
xbmcplugin.endOfDirectory(handle)
''' % (media, ADDON))

    add("listing_sorts", '''
for n in dir(xbmcplugin):
    if n.startswith("SORT_METHOD_"):
        xbmcplugin.addSortMethod(handle, getattr(xbmcplugin, n))
xbmcplugin.endOfDirectory(handle)
''')

    for c in core.CONTENT_TYPES:
        add("listing_content_" + c, 'xbmcplugin.setContent(handle, "%s")\nxbmcplugin.endOfDirectory(handle)\n' % c)
    add("listing_content_unknown", 'xbmcplugin.setContent(handle, "bogus")\nxbmcplugin.endOfDirectory(handle)\n')
    add("listing_failed", 'xbmcplugin.endOfDirectory(handle, succeeded=False)\n')
    add("listing_special_text", '''
for label in ("Caf\\u00e9 \\u2013 \\u65e5\\u672c\\u8a9e", "Smile \\U0001F600 here", "Fake\\u202etxt.exe", "Tab\\there", "Lone \\ud800 surrogate"):
    xbmcplugin.addDirectoryItem(handle, "plugin://%s/?l=1", xbmcgui.ListItem(label), True)
xbmcplugin.endOfDirectory(handle)
''' % ADDON)

    # ---- streams
    add("resolve_plain", 'xbmcplugin.setResolvedUrl(handle, True, xbmcgui.ListItem(path="https://example.com/video.mp4"))\n')
    add("resolve_headers_subtitles", '''
li = xbmcgui.ListItem("Episode 1", path="https://cdn.example.com/a.m3u8|User-Agent=Mozilla%2F5.0&Referer=https%3A%2F%2Fexample.com%2F")
li.setSubtitles(["https://example.com/s.srt", here + "/sub.vtt"])
xbmcplugin.setResolvedUrl(handle, True, li)
''')
    add("resolve_failed", 'xbmcplugin.setResolvedUrl(handle, False, xbmcgui.ListItem())\n')
    add("resolve_lan", 'xbmcplugin.setResolvedUrl(handle, True, xbmcgui.ListItem(path="http://192.168.1.20:8096/stream.mkv"))\n')
    add("resolve_rtsp", 'xbmcplugin.setResolvedUrl(handle, True, xbmcgui.ListItem(path="rtsp://example.com/live"))\n')
    add("resolve_player", 'xbmc.Player().play("https://example.com/p.mp4")\n')

    # ---- errors
    add("error_exception", '''
def inner():
    raise ValueError("boom")
inner()
''')
    add("error_unsupported", 'xbmcgui.WindowXML("a.xml", here).doModal()\n')
    add("nothing", "pass\n")

    # ---- dialogs: one add-on asks everything, in this order, and every question is recorded
    names = ["ok", "yesno", "yesnocustom", "select", "multiselect", "input_alphanum", "input_password", "input_numeric", "input_date",
             "input_time", "input_ip", "notification", "notification_builtin", "keyboard", "keyboard_hidden", "textviewer"]
    host = add("listing_after_dialogs", '''
d = xbmcgui.Dialog()
d.ok("Head", "Line one", "Line two")
d.yesno("Head", "Question?", nolabel="Nope", yeslabel="Yep")
d.yesnocustom("Head", "Question?", "Custom", nolabel="No", yeslabel="Yes")
d.select("Pick one", ["a", "b", "c"], preselect=1)
d.multiselect("Pick many", ["x", "y", "z"])
d.input("Name", "default")
d.input("Secret", type=xbmcgui.INPUT_PASSWORD)
d.input("Digits", type=xbmcgui.INPUT_NUMERIC)
d.input("Day", type=xbmcgui.INPUT_DATE)
d.input("Hour", type=xbmcgui.INPUT_TIME)
d.input("Address", type=xbmcgui.INPUT_IPADDRESS)
d.notification("Head", "Message")
xbmc.executebuiltin("Notification(Head,Built in)")
k = xbmc.Keyboard("typed", "Heading")
k.doModal()
k = xbmc.Keyboard("", "Hidden heading", True)
k.doModal()
d.textviewer("Long", "Some long text")
xbmcplugin.endOfDirectory(handle)
''')
    assert len(host.dialogs) == len(names), (len(host.dialogs), names)
    for n, msg in zip(names, host.dialogs):
        out.append(("dialog_" + n, dump(msg)))
    return out


def kt(s):
    r = []
    for ch in s:
        o = ord(ch)
        if ch == "\\":
            r.append("\\\\")
        elif ch == '"':
            r.append('\\"')
        elif ch == "$":
            r.append("\\$")
        elif 0x20 <= o < 0x7F:
            r.append(ch)
        elif o > 0xFFFF:
            o -= 0x10000
            r.append("\\u%04x\\u%04x" % (0xD800 + (o >> 10), 0xDC00 + (o & 0x3FF)))
        else:
            r.append("\\u%04x" % o)
    return "".join(r)


def kotlin():
    sort_names = sorted({v for v in xbmcplugin._SORT_NAMES.values() if v})
    lines = [
        "// EVLC: generated by application/engine-app/src/test/python/make_ir_samples.py from real runs of the Kodi shim. Do not edit by hand:",
        "// change the shim or the generator, run `python3 -I application/engine-app/src/test/python/make_ir_samples.py`, commit both.",
        "package org.videolan.vlc.addons.engine",
        "",
        "/** EVLC: add-on engine, one message that the Python side really produced (see ShimContractTest). */",
        "internal class ShimSample(val name: String, val json: String)",
        "",
        "internal object ShimSamples {",
        "    /** the names the Python side can send, taken from the shim itself */",
    ]
    for ident, values in (("contentTypes", core.CONTENT_TYPES), ("sortNames", sort_names), ("mediaTypes", core.MEDIA_TYPES), ("artKeys", core.ART_KEYS)):
        lines.append("    val %s: List<String> = listOf(%s)" % (ident, ", ".join('"%s"' % kt(v) for v in values)))
    lines += ["", "    val all: List<ShimSample> = listOf("]
    items = samples()
    for i, (name, text) in enumerate(items):
        assert len(text) < 30000, name
        lines.append('        ShimSample("%s", "%s")%s' % (name, kt(text), "," if i + 1 < len(items) else ""))
    lines += ["    )", "}", ""]
    return "\n".join(lines)


if __name__ == "__main__":
    text = kotlin()
    if "--check" in sys.argv:
        with open(OUT, encoding="utf-8") as f:
            have = f.read()
        if have != text:
            print("ShimSamples.kt is out of date: run make_ir_samples.py and commit the result")
            sys.exit(1)
        print("ShimSamples.kt is up to date (%d samples)" % text.count("ShimSample(\""))
    else:
        with open(OUT, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        print("wrote %s (%d samples)" % (OUT, text.count("ShimSample(\"")))
