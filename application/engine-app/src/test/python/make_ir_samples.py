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
DEMO = os.path.abspath(os.path.join(HERE, "..", "..", "main", "assets", "demo-addon", "plugin.video.evlc.demo"))
DEMO_ID = "plugin.video.evlc.demo"
OUT = os.path.join(REPO, "application", "vlc-android", "test", "org", "videolan", "vlc", "addons", "engine", "ShimSamples.kt")
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import core, engine, runner  # noqa: E402
import xbmcplugin  # noqa: E402

ADDON = "plugin.video.test"
PRE = "import sys, xbmc, xbmcgui, xbmcplugin, xbmcaddon\nhandle = int(sys.argv[1])\naddon = xbmcaddon.Addon()\nhere = addon.getAddonInfo('path')\n"


class Recorder(core.Host):
    """EVLC as the samples need it: every dialog is recorded and answered with 'cancelled'."""

    def __init__(self):
        self.dialogs = []
        self.calls = []

    def call(self, op, args):
        self.calls.append((op, args))
        if op == "dialog":
            self.dialogs.append(args["message"])
            return {"result": None}
        return None


def run(code, url="plugin://%s/" % ADDON, host=None):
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
        host = host or Recorder()
        return runner.run_plugin(request, host), host
    finally:
        shutil.rmtree(tmp, True)


class WindowRecorder(Recorder):
    """An app that can show windows: it says yes to open, sends the person's back action with the first sync and records every call."""

    def __init__(self):
        Recorder.__init__(self)
        self.syncs = 0

    def call(self, op, args):
        if op != "window":
            return Recorder.call(self, op, args)
        self.calls.append((op, args))
        if args["action"] == "open":
            return {"shown": True}
        if args["action"] == "sync":
            self.syncs += 1
            return {"events": [{"type": "action", "id": 92}]} if self.syncs > 1 else {"events": [{"type": "click", "id": 1000, "position": 1}]}
        return {}


class DemoBridge:
    """The Java side of the engine for the demo add-on: records the questions and answers them."""

    def __init__(self, answers=None):
        self.calls = []
        self.answers = answers or {}

    def hostCall(self, op, args_json):
        args = json.loads(args_json)
        self.calls.append((op, args))
        if op == "dialog":
            return json.dumps({"result": self.answers.get(args["message"]["type"])})
        if op == "progress":
            return json.dumps({"canceled": False})
        return "null"


def run_demo(query, bridge):
    """The real demo add-on of the engine app, through the same entry as the engine (evlc_kodi.engine.run). Returns the result as a dict."""
    tmp = tempfile.mkdtemp(prefix="evlc-samples-")
    try:
        shutil.copytree(DEMO, os.path.join(tmp, "addons", DEMO_ID))
        a = {"name": "EVLC demo add-on", "version": "1.0.0", "entry": "default.py", "settings": {}, "strings": {}, "info": {"author": "EVLC"}}
        request = {"url": "plugin://" + DEMO_ID + "/" + query, "handle": 1, "addon": DEMO_ID, "addons": {DEMO_ID: a}}
        return json.loads(engine.run(json.dumps(request), tmp, bridge))
    finally:
        shutil.rmtree(tmp, True)


def clean_trace(detail):
    # the lines that only point at the place in a line (~~~^^^) are drawn differently by Python 3.11 and 3.13: left out
    return "\n".join(l for l in detail.split("\n") if l.strip(" ~^") or not l.strip())


def dump(obj):
    """The text the Java side hands to the app: the same call as run_plugin_json, with the keys in a fixed order."""
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def samples():
    """Returns the messages (name, JSON) and the questions of the add-ons to EVLC (name, op, JSON of the arguments)."""
    out = []
    questions = []

    def add(name, code, url=None, wrapper=False, host=None):
        result, host = run(code, url, host) if url else run(code, host=host)
        ir = result["ir"]
        if ir.get("detail"):
            ir["detail"] = clean_trace(ir["detail"])
        out.append((name, dump(result if wrapper else ir)))
        return host

    # ---- listings
    listing_full = '''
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
''' % (ADDON, ADDON, ADDON, ADDON)
    add("listing_full", listing_full)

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
    # the same questions as the engine sends them to EVLC: {"addon": ..., "message": <dialog>}
    assert len(host.calls) == len(names)
    for n, (op, args) in zip(names, host.calls):
        questions.append(("host_dialog_" + n, op, dump(args)))

    # ---- the other questions an add-on can ask EVLC
    host = add("listing_after_host_calls", '''
bar = xbmcgui.DialogProgress()
bar.create("Head", "Text")
bar.update(50, "Half")
bar.close()
bg = xbmcgui.DialogProgressBG()
bg.create("Background", "Text")
bg.update(10, "Background", "Message")
bg.close()
addon.setSetting("quality.max", "1080p")
addon.openSettings()
xbmc.executebuiltin("Container.Refresh")
xbmc.executebuiltin("RunPlugin(plugin://%s/?a=1)")
xbmcplugin.endOfDirectory(handle)
''' % ADDON)
    for i, (op, args) in enumerate(host.calls):
        questions.append(("host_misc_%02d_%s" % (i, op), op, dump(args)))

    # ---- a window that the add-on draws itself: what the engine tells EVLC about it (open, sync, close)
    host = add("listing_after_window", '''
class W(xbmcgui.WindowXMLDialog):
    def onInit(self):
        self.setProperty("release_title", "Title [COLOR red]red[/COLOR]")
        lst = self.getControl(1000)
        li = xbmcgui.ListItem("Source one", "2 GB")
        li.setProperties({"quality": "1080", "provider": "nyaa", "seeders": "12"})
        lst.addItem(li)
        lst.addItem(xbmcgui.ListItem("Source two"))
        self.getControl(2000).setLabel("Trying source one", label2="1 of 2")
        self.getControl(2001).setText("Some long text")
        self.getControl(3014).setPercent(40)
        self.addControl(xbmcgui.ControlButton(0, 0, 10, 10, "Cancel"))
        self.addControl(xbmcgui.ControlRadioButton(0, 0, 10, 10, "Auto next"))
        self.setFocusId(1000)
    def onAction(self, action):
        if action.getId() in (92, 10):
            self.close()
W("resolver.xml", here).doModal()
xbmcplugin.endOfDirectory(handle)
''', host=WindowRecorder())
    for i, (op, args) in enumerate(host.calls):
        if op == "window":
            questions.append(("host_window_%02d_%s" % (i, args["action"]), op, dump(args)))

    # ---- what the engine sends back after a run: the message and the log
    add("run_listing_full", listing_full + 'xbmc.log("first", xbmc.LOGINFO)\nxbmc.log("second", xbmc.LOGERROR)\n', wrapper=True)
    add("run_error_exception", "def inner():\n    raise ValueError('boom')\ninner()\n", wrapper=True)
    add("run_log_levels", 'for n, l in enumerate([xbmc.LOGDEBUG, xbmc.LOGINFO, xbmc.LOGWARNING, xbmc.LOGERROR, xbmc.LOGFATAL]):\n    xbmc.log("level %d" % n, l)\n'
        'xbmcplugin.endOfDirectory(handle)\n', wrapper=True)

    # ---- the demo add-on of the engine app, run the way the engine runs it (the routes that do not depend on the machine they run on)
    for route, query in (("root", ""), ("list", "?action=list"), ("ask", "?action=ask"), ("play", "?action=play&n=2"), ("progress", "?action=progress"),
                         ("error", "?action=error"), ("window", "?action=window"), ("unknown", "?action=nonsense")):
        bridge = DemoBridge({"yesno": True, "select": 1, "input": "word"})
        result = run_demo(query, bridge)
        if result["ir"].get("detail"):
            result["ir"]["detail"] = clean_trace(result["ir"]["detail"])
        out.append(("run_demo_" + route, dump(result)))
        for i, (op, args) in enumerate(bridge.calls):
            questions.append(("host_demo_%s_%02d_%s" % (route, i, op), op, dump(args)))
    return out, questions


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
        "/** EVLC: add-on engine, one message that the Python side really produced (see ShimContractTest). A name that starts with run_ is a whole run result. */",
        "internal class ShimSample(val name: String, val json: String)",
        "",
        "/** EVLC: add-on engine, one question of a running add-on to EVLC, as the engine sends it: the name of the call and its arguments (JSON). */",
        "internal class ShimHostCall(val name: String, val op: String, val args: String)",
        "",
        "internal object ShimSamples {",
        "    /** the names the Python side can send, taken from the shim itself */",
    ]
    for ident, values in (("contentTypes", core.CONTENT_TYPES), ("sortNames", sort_names), ("mediaTypes", core.MEDIA_TYPES), ("artKeys", core.ART_KEYS)):
        lines.append("    val %s: List<String> = listOf(%s)" % (ident, ", ".join('"%s"' % kt(v) for v in values)))
    lines += ["", "    val all: List<ShimSample> = listOf("]
    items, questions = samples()
    for i, (name, text) in enumerate(items):
        assert len(text) < 30000, name
        lines.append('        ShimSample("%s", "%s")%s' % (name, kt(text), "," if i + 1 < len(items) else ""))
    lines += ["    )", "", "    val hostCalls: List<ShimHostCall> = listOf("]
    for i, (name, op, text) in enumerate(questions):
        assert len(text) < 30000, name
        lines.append('        ShimHostCall("%s", "%s", "%s")%s' % (name, op, kt(text), "," if i + 1 < len(questions) else ""))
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
        print("ShimSamples.kt is up to date (%d samples, %d questions)" % (text.count("ShimSample(\""), text.count("ShimHostCall(\"")))
    else:
        with open(OUT, "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        print("wrote %s (%d samples, %d questions)" % (OUT, text.count("ShimSample(\""), text.count("ShimHostCall(\"")))
