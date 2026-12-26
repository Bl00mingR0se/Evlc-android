# EVLC: add-on engine. Tests of the Kodi shim (application/engine-app/src/main/python). Every add-on here is a few lines written for the test:
# no add-on from outside is run. Run with Python 3.11 and 3.13 (the two versions the engine uses):
#   python3.13 -I application/engine-app/src/test/python/test_kodi_shim.py
import json
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import core, runner  # noqa: E402


class FakeHost(core.Host):
    """EVLC as the tests need it: it records every call and answers dialogs from a script."""

    def __init__(self, answers=None):
        self.calls = []
        self.answers = list(answers or [])

    def call(self, op, args):
        self.calls.append((op, args))
        if op == "dialog":
            return {"result": self.answers.pop(0) if self.answers else None}
        if op == "progress":
            return {"canceled": args.get("percent") == 99}
        return None


class ShimTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="evlc-shim-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.before_modules = set(sys.modules)

    # a small add-on on disk and the request that runs it
    def make_addon(self, addon_id, files, library=None, settings=None, entry="default.py"):
        path = os.path.join(self.tmp, "addons", addon_id)
        profile = os.path.join(self.tmp, "data", addon_id)
        os.makedirs(profile, exist_ok=True)
        for name, text in files.items():
            full = os.path.join(path, *name.split("/"))
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8") as f:
                f.write(text)
        a = {"name": addon_id, "version": "1.0.0", "path": path, "profile": profile, "entry": entry, "settings": settings or {},
             "strings": {"30000": "Hello"}, "info": {"author": "tester", "icon": "icon.png"}}
        if library is not None:
            a["library"] = library
        return a

    def run_addon(self, addons, main, url="plugin://x/", host=None, handle=1):
        os.makedirs(os.path.join(self.tmp, "home"), exist_ok=True)
        os.makedirs(os.path.join(self.tmp, "temp"), exist_ok=True)
        request = {"url": url, "handle": handle, "addon": main, "addons": addons,
                   "roots": {"home": os.path.join(self.tmp, "home"), "temp": os.path.join(self.tmp, "temp")}}
        return runner.run_plugin(request, host or FakeHost())

    def one(self, code, extra=None, settings=None, url="plugin://plugin.video.test/", host=None, others=None):
        files = {"default.py": code}
        files.update(extra or {})
        addons = {"plugin.video.test": self.make_addon("plugin.video.test", files, settings=settings)}
        addons.update(others or {})
        return self.run_addon(addons, "plugin.video.test", url, host)

    # ------------------------------------------------------------------ listings
    def test_listing(self):
        out = self.one('''
import sys, xbmcgui, xbmcplugin, xbmcaddon
handle = int(sys.argv[1])
addon = xbmcaddon.Addon()
xbmcplugin.setContent(handle, "tvshows")
xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_LABEL)
xbmcplugin.addSortMethod(handle, xbmcplugin.SORT_METHOD_LABEL)
li = xbmcgui.ListItem("Show one", "extra")
li.setArt({"thumb": "http://example.com/t.png", "fanart": addon.getAddonInfo("path") + "/fanart.jpg", "poster": "C:/nowhere.png", "other": "x"})
tag = li.getVideoInfoTag()
tag.setTitle("Show one"); tag.setYear(2020); tag.setPlot("A plot"); tag.setDuration(1500); tag.setMediaType("tvshow")
li.setInfo("video", {"genre": ["Drama", "Comedy"], "rating": 7.5, "premiered": "2020-01-31", "tvshowtitle": "Show"})
li.setProperty("Foo", "bar")
li.addContextMenuItems([("Info", "RunPlugin(plugin://plugin.video.test/?action=info)"), ("Skip", "Action(Info)")])
xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.test/?action=list&id=1", li, True)
p = xbmcgui.ListItem("Episode")
p.setProperty("IsPlayable", "true")
xbmcplugin.addDirectoryItems(handle, [("plugin://plugin.video.test/?action=play", p, False)])
n = xbmcgui.ListItem("Info only"); n.setProperty("IsPlayable", "false")
xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.test/?action=none", n)
xbmcplugin.endOfDirectory(handle, cacheToDisc=False)
''')
        ir = out["ir"]
        self.assertEqual(ir["kind"], "listing")
        self.assertEqual(ir["content"], "tvshows")
        self.assertEqual(ir["sort"], ["label"])
        self.assertFalse(ir["cache"])
        a, b, c = ir["items"]
        self.assertEqual((a["label"], a["label2"], a["folder"], a["playable"]), ("Show one", "extra", True, False))
        self.assertEqual(a["path"], "plugin://plugin.video.test/?action=list&id=1")
        self.assertEqual(a["art"]["thumb"], "http://example.com/t.png")
        self.assertEqual(a["art"]["fanart"], "addon://plugin.video.test/fanart.jpg")
        self.assertNotIn("poster", a["art"])
        self.assertNotIn("other", a["art"])
        self.assertEqual(a["info"], {"title": "Show one", "plot": "A plot", "year": 2020, "duration": 1500, "genre": "Drama, Comedy",
                                     "mediatype": "tvshow", "rating": 7.5, "premiered": "2020-01-31", "showtitle": "Show"})
        self.assertEqual(a["context"], [{"label": "Info", "path": "plugin://plugin.video.test/?action=info"}])
        self.assertEqual(a["props"], {"Foo": "bar"})
        self.assertEqual((b["folder"], b["playable"]), (False, True))
        self.assertEqual((c["folder"], c["playable"]), (False, False))
        json.dumps(ir)  # plain data only

    def test_listing_without_end_of_directory(self):
        out = self.one('import xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem("x"), True)\n')
        self.assertEqual(out["ir"]["kind"], "listing")
        self.assertEqual(len(out["ir"]["items"]), 1)

    def test_nothing_returned(self):
        out = self.one("x = 1\n")
        self.assertEqual(out["ir"]["kind"], "error")

    def test_argv_like_kodi(self):
        out = self.one('''
import sys, xbmcplugin, xbmcgui
xbmcplugin.addDirectoryItem(int(sys.argv[1]), "plugin://a/", xbmcgui.ListItem(repr(sys.argv)), True)
xbmcplugin.endOfDirectory(int(sys.argv[1]))
''', url="plugin://plugin.video.test/shows/?a=1&b=2", host=None)
        self.assertEqual(out["ir"]["items"][0]["label"], repr(["plugin://plugin.video.test/shows/", "1", "?a=1&b=2", "resume:false"]))

    # ------------------------------------------------------------------ playing
    def test_resolve_with_headers_and_subtitles(self):
        out = self.one('''
import sys, xbmcgui, xbmcplugin
li = xbmcgui.ListItem("Episode 1", path="https://example.com/v.m3u8|User-Agent=Foo%20Bar&Referer=https%3A%2F%2Fexample.com%2F")
li.setSubtitles(["https://example.com/s.srt", "/nope/local.srt"])
xbmcplugin.setResolvedUrl(int(sys.argv[1]), True, li)
xbmcplugin.setResolvedUrl(int(sys.argv[1]), False, xbmcgui.ListItem())
''')
        ir = out["ir"]
        self.assertEqual(ir, {"v": 1, "kind": "resolve", "succeeded": True, "url": "https://example.com/v.m3u8",
                              "headers": {"User-Agent": "Foo Bar", "Referer": "https://example.com/"},
                              "subtitles": ["https://example.com/s.srt"], "title": "Episode 1"})

    def test_resolve_failed(self):
        out = self.one("import xbmcgui, xbmcplugin\nxbmcplugin.setResolvedUrl(1, False, xbmcgui.ListItem())\n")
        self.assertEqual((out["ir"]["kind"], out["ir"]["succeeded"]), ("resolve", False))

    def test_player_play_is_a_resolve(self):
        out = self.one('import xbmc, xbmcgui\nxbmc.Player().play("https://example.com/a.mp4", xbmcgui.ListItem("A"))\n')
        self.assertEqual(out["ir"]["url"], "https://example.com/a.mp4")
        out = self.one('import xbmc\nxbmc.executebuiltin("PlayMedia(https://example.com/b.mp4)")\n')
        self.assertEqual(out["ir"]["url"], "https://example.com/b.mp4")

    # ------------------------------------------------------------------ dialogs and settings
    def test_dialogs(self):
        host = FakeHost([True, 2, "typed", True, [0, 2], "kb text"])
        out = self.one('''
import xbmc, xbmcgui, xbmcplugin
d = xbmcgui.Dialog()
a = d.yesno("Heading", "Question?", nolabel="Nope", yeslabel="Yep")
b = d.select("Pick", ["a", "b", xbmcgui.ListItem("c")])
c = d.input("Name", "dflt", type=xbmcgui.INPUT_ALPHANUM)
d.ok("Done", "line one", "line two")
m = d.multiselect("Many", ["x", "y", "z"])
k = xbmc.Keyboard("start", "Search"); k.doModal()
result = [a, b, c, m, k.isConfirmed(), k.getText(), d.yesno("Again", "cancelled?")]
xbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(repr(result)), True)
xbmcplugin.endOfDirectory(1)
''', host=host)
        sent = [args["message"] for op, args in host.calls if op == "dialog"]
        self.assertEqual([m["type"] for m in sent], ["yesno", "select", "input", "ok", "multiselect", "input", "yesno"])
        self.assertEqual(sent[0]["options"], ["Nope", "Yep"])
        self.assertEqual(sent[1]["options"], ["a", "b", "c"])
        self.assertEqual(sent[3]["text"], "line one\nline two")
        for m in sent:
            self.assertEqual((m["v"], m["kind"]), (1, "dialog"))
        self.assertEqual(out["ir"]["items"][0]["label"], repr([True, 2, "typed", [0, 2], True, "kb text", False]))

    def test_dialog_cancelled_gives_kodi_answers(self):
        out = self.one('''
import xbmcgui, xbmcplugin
d = xbmcgui.Dialog()
r = [d.yesno("a", "b"), d.select("p", ["x"]), d.input("n"), d.multiselect("m", ["x"])]
xbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(repr(r)), True)
xbmcplugin.endOfDirectory(1)
''')
        self.assertEqual(out["ir"]["items"][0]["label"], repr([False, -1, "", None]))

    def test_settings(self):
        host = FakeHost()
        out = self.one('''
import xbmcgui, xbmcplugin, xbmcaddon
a = xbmcaddon.Addon()
r = [a.getSetting("name"), a.getSettingBool("on"), a.getSettingInt("n"), a.getSettingNumber("f"), a.getSetting("missing"), a.getLocalizedString(30000)]
a.setSetting("name", "new")
a.setSettingBool("on", False)
r += [a.getSetting("name"), a.getSetting("on")]
xbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(repr(r)), True)
xbmcplugin.endOfDirectory(1)
''', settings={"name": "old", "on": "true", "n": "7", "f": "2.5"}, host=host)
        self.assertEqual(out["ir"]["items"][0]["label"], repr(["old", True, 7, 2.5, "", "Hello", "new", "false"]))
        sets = [args for op, args in host.calls if op == "setting_set"]
        self.assertEqual([(s["key"], s["value"]) for s in sets], [("name", "new"), ("on", "false")])

    def test_unknown_addon_id(self):
        out = self.one('import xbmcaddon\nxbmcaddon.Addon("nope.nothing")\n')
        self.assertEqual(out["ir"]["kind"], "error")
        self.assertIn("RuntimeError", out["ir"]["message"])

    # ------------------------------------------------------------------ files
    def test_files_stay_inside_the_sandbox(self):
        secret = os.path.join(self.tmp, "secret.txt")
        with open(secret, "w") as f:
            f.write("x")
        out = self.one('''
import os, xbmc, xbmcvfs, xbmcgui, xbmcplugin, xbmcaddon
prof = xbmcvfs.translatePath("special://profile/addon_data/plugin.video.test/")
r = []
r.append(xbmcvfs.mkdirs(prof + "cache"))
with xbmcvfs.File(prof + "cache/a.txt", "w") as f:
    r.append(f.write("hello"))
r.append(xbmcvfs.exists(prof + "cache/a.txt"))
with xbmcvfs.File(prof + "cache/a.txt") as f:
    r.append(f.read())
r.append(xbmcvfs.listdir(prof + "cache"))
r.append(xbmcvfs.copy(prof + "cache/a.txt", prof + "cache/b.txt"))
r.append(xbmcvfs.delete(prof + "cache/a.txt"))
r.append(xbmcvfs.exists("special://home/addons/plugin.video.test/default.py"))
r.append(xbmcvfs.exists(SECRET))                       # outside everything: not even seen
r.append(xbmcvfs.delete(SECRET))                       # outside: refused
r.append(xbmcvfs.delete("special://home/addons/plugin.video.test/default.py"))   # the add-on's own code: read only
r.append(xbmcvfs.mkdirs("special://home/userdata/ok"))   # its home folder: fine
try:
    xbmcvfs.translatePath("special://profile/addon_data/other.addon/")
    r.append("no error")
except PermissionError:
    r.append("denied")
xbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(repr(r)), True)
xbmcplugin.endOfDirectory(1)
'''.replace("SECRET", repr(secret)))
        label = out["ir"]["items"][0]["label"]
        self.assertEqual(eval(label), [True, True, True, "hello", ([], ["a.txt"]), True, True, True, False, False, False, True, "denied"])
        self.assertTrue(os.path.exists(secret))
        self.assertTrue(os.path.exists(os.path.join(self.tmp, "addons", "plugin.video.test", "default.py")))

    # ------------------------------------------------------------------ errors, windows, isolation between runs
    def test_error_has_a_short_traceback(self):
        out = self.one("def f():\n    raise ValueError('boom')\nf()\n")
        ir = out["ir"]
        self.assertEqual(ir["kind"], "error")
        self.assertIn("ValueError", ir["message"])
        self.assertIn("boom", ir["detail"])
        self.assertIn("<plugin.video.test>", ir["detail"])
        self.assertNotIn(self.tmp, ir["detail"])

    def test_listing_that_was_finished_survives_a_later_error(self):
        out = self.one('import xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem("x"), True)\nxbmcplugin.endOfDirectory(1)\nraise KeyError("late")\n')
        self.assertEqual(out["ir"]["kind"], "listing")
        self.assertTrue(any("KeyError" in text for _, text in out["log"]))

    def test_error_before_the_end_is_an_error(self):
        out = self.one('import xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem("x"), True)\nraise KeyError("early")\n')
        self.assertEqual(out["ir"]["kind"], "error")

    def test_a_window_the_add_on_draws_is_not_available(self):
        out = self.one('''
import xbmcgui
class W(xbmcgui.WindowXMLDialog):
    def __init__(self, xml, path):
        xbmcgui.WindowXMLDialog.__init__(self, xml, path)
W("a.xml", "/x").doModal()
''')
        self.assertEqual(out["ir"]["kind"], "error")
        self.assertIn("does not have", out["ir"]["message"])

    def test_system_exit_is_the_end_of_the_script(self):
        out = self.one('import sys, xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem("x"), True)\nsys.exit(0)\n')
        self.assertEqual(out["ir"]["kind"], "listing")

    def test_modules_path_and_argv_are_restored(self):
        path0, argv0 = list(sys.path), list(sys.argv)
        self.one("import helper\nimport xbmcplugin\nxbmcplugin.endOfDirectory(1)\n", extra={"helper.py": "VALUE = 1\n"})
        self.assertEqual(sys.path, path0)
        self.assertEqual(sys.argv, argv0)
        self.assertNotIn("helper", sys.modules)
        self.assertIsNone(core._current)

    def test_two_runs_share_nothing(self):
        code = "import builtins\nn = getattr(builtins, 'evlc_probe', 0)\nimport helper\nimport xbmcplugin\nxbmcplugin.endOfDirectory(1)\n"
        self.one(code, extra={"helper.py": "import builtins\nbuiltins.evlc_probe = getattr(builtins, 'evlc_probe', 0) + 1\nCOUNT = 1\n"})
        self.addCleanup(lambda: hasattr(__import__("builtins"), "evlc_probe") and delattr(__import__("builtins"), "evlc_probe"))
        self.assertNotIn("helper", sys.modules)

    def test_module_of_another_addon(self):
        dep = self.make_addon("script.module.dep", {"lib/depmod.py": "def hello():\n    return 'from dep'\n"}, library="lib")
        out = self.one('import depmod, xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(depmod.hello()), True)\nxbmcplugin.endOfDirectory(1)\n',
                       others={"script.module.dep": dep})
        self.assertEqual(out["ir"]["items"][0]["label"], "from dep")
        self.assertNotIn("depmod", sys.modules)

    def test_window_properties_last_for_the_session(self):
        self.one('import xbmcgui\nxbmcgui.Window(10000).setProperty("evlc.test", "1")\nimport xbmcplugin\nxbmcplugin.endOfDirectory(1)\n')
        out = self.one('import xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/", xbmcgui.ListItem(xbmcgui.Window(10000).getProperty("evlc.test")), True)\nxbmcplugin.endOfDirectory(1)\n')
        self.assertEqual(out["ir"]["items"][0]["label"], "1")
        core.WINDOW_PROPERTIES.clear()

    def test_json_in_and_out(self):
        addons = {"plugin.video.test": self.make_addon("plugin.video.test", {"default.py": "import xbmcplugin\nxbmcplugin.endOfDirectory(1)\n"})}
        request = {"url": "plugin://plugin.video.test/", "handle": 1, "addon": "plugin.video.test", "addons": addons,
                   "roots": {"home": os.path.join(self.tmp, "home"), "temp": os.path.join(self.tmp, "temp")}}
        out = json.loads(runner.run_plugin_json(json.dumps(request)))
        self.assertEqual(out["ir"]["kind"], "listing")
        bad = json.loads(runner.run_plugin_json("{not json"))
        self.assertEqual(bad["ir"]["kind"], "error")

    # ------------------------------------------------------------------ small pieces
    def test_context_path_forms(self):
        cp = core.context_path
        self.assertEqual(cp("RunPlugin(plugin://a/?x=1)"), "plugin://a/?x=1")
        self.assertEqual(cp('RunPlugin("plugin://a/?x=1,2")'), "plugin://a/?x=1,2")
        self.assertEqual(cp("Container.Update(plugin://a/?x=1,replace)"), "plugin://a/?x=1")
        self.assertEqual(cp("ActivateWindow(Videos,plugin://a/?x=1,return)"), "plugin://a/?x=1")
        self.assertIsNone(cp("Action(Info)"))

    def test_info_conversions(self):
        i = core.info_message({"duration": "1:30:00", "year": "2019", "rating": 11, "season": "-1", "mediatype": "bogus", "aired": "2020-02-03"})
        self.assertEqual(i, {"duration": 5400, "year": 2019, "premiered": "2020-02-03"})

    def test_convert_language_and_regions(self):
        import xbmc
        self.assertEqual(xbmc.convertLanguage("English", xbmc.ISO_639_1), "en")
        self.assertEqual(xbmc.convertLanguage("es", xbmc.ENGLISH_NAME), "Spanish")
        self.assertEqual(xbmc.convertLanguage("jpn", xbmc.ISO_639_1), "ja")
        self.assertEqual(xbmc.convertLanguage("klingon", xbmc.ISO_639_1), "")
        self.assertEqual(json.loads(xbmc.executeJSONRPC('{"jsonrpc":"2.0","method":"X","id":7}'))["id"], 7)

    def test_listing_items_are_capped(self):
        out = self.one('import xbmcgui, xbmcplugin\nfor i in range(%d):\n    xbmcplugin.addDirectoryItem(1, "plugin://a/?i=%%d" %% i, xbmcgui.ListItem("x"), True)\nxbmcplugin.endOfDirectory(1)\n' % (core.MAX_ITEMS + 50))
        self.assertEqual(len(out["ir"]["items"]), core.MAX_ITEMS)

    # ------------------------------------------------------------------ what leaves the engine
    def test_error_detail_shows_neither_engine_nor_phone_paths(self):
        out = self.one("def f():\n    raise ValueError('boom')\nf()\n")
        detail = out["ir"]["detail"]
        self.assertIn("ValueError: boom", detail)
        self.assertIn("<plugin.video.test>/default.py", detail)
        self.assertNotIn("runner.py", detail)
        self.assertNotIn(self.tmp, detail)
        out = self.one("import xbmcaddon\nxbmcaddon.Addon('not.installed')\n")
        detail = out["ir"]["detail"]
        self.assertIn("<evlc>", detail)
        self.assertNotIn(os.path.dirname(os.path.abspath(core.__file__)), detail)

    def test_a_lone_surrogate_cannot_break_the_result(self):
        code = 'import xbmcgui, xbmcplugin\nxbmcplugin.addDirectoryItem(1, "plugin://a/?x=1", xbmcgui.ListItem("Lone \\ud800 and pair \\ud83d\\ude00"), True)\nxbmcplugin.endOfDirectory(1)\n'
        label = self.one(code)["ir"]["items"][0]["label"]
        label.encode("utf-8")
        self.assertEqual(label, "Lone \ufffd and pair \U0001F600")
        real = runner.run_plugin
        runner.run_plugin = lambda request, host=None: {"ir": {"v": 1, "kind": "error", "message": "x\ud800", "detail": ""}, "log": []}
        try:
            text = runner.run_plugin_json("{}")
        finally:
            runner.run_plugin = real
        text.encode("utf-8")
        self.assertEqual(json.loads(text)["ir"]["kind"], "error")

    def test_the_folder_of_all_add_ons_can_be_asked_for(self):
        # EVLC: Otaku asks for special://home/addons/ before it does anything else (dev7 stopped there with "unknown add-on")
        os.makedirs(os.path.join(self.tmp, "addons", "script.module.not.in.this.run"))
        helper = self.make_addon("script.module.helper", {"lib.py": "X = 1\n"})
        out = self.one('''
import os, sys, xbmcgui, xbmcplugin, xbmcvfs
facts = []
root = xbmcvfs.translatePath("special://home/addons/")
facts.append("slash" if root.endswith(os.sep) else "no slash")
facts.append("exists" if xbmcvfs.exists(root) else "missing")
facts.append(",".join(xbmcvfs.listdir(root)[0]))
facts.append("other visible" if xbmcvfs.exists(root + "script.module.not.in.this.run") else "other hidden")
facts.append("own visible" if xbmcvfs.exists(root + "plugin.video.test/default.py") else "own hidden")
facts.append("helper path ok" if xbmcvfs.translatePath("special://home/addons/script.module.helper/lib.py") == os.path.join(root, "script.module.helper", "lib.py") else "helper path wrong")
facts.append("made a folder" if xbmcvfs.mkdirs(root + "new.folder") else "may not write")
facts.append("wrote a file" if xbmcvfs.File(root + "x.txt", "w").write("x") else "may not write a file")
handle = int(sys.argv[1])
for f in facts:
    xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.test/?f=1", xbmcgui.ListItem(f), False)
xbmcplugin.endOfDirectory(handle)
''', others={"script.module.helper": helper})
        self.assertEqual([i["label"] for i in out["ir"]["items"]],
                         ["slash", "exists", "plugin.video.test,script.module.helper", "other hidden", "own visible", "helper path ok",
                          "may not write", "may not write a file"])
        self.assertFalse(os.path.exists(os.path.join(self.tmp, "addons", "new.folder")))

    def test_the_add_ons_that_kodi_has_built_in(self):
        # EVLC: Otaku reads the version of Kodi with Addon("xbmc.addon") while it starts (the next stop after the folder of the add-ons)
        out = self.one('''
import sys, xbmcaddon, xbmcgui, xbmcplugin
facts = []
core_addon = xbmcaddon.Addon("xbmc.addon")
facts.append(str(float(core_addon.getAddonInfo("version")[:4])))
facts.append(xbmcaddon.Addon("xbmc.python").getAddonInfo("version"))
facts.append(core_addon.getAddonInfo("id"))
facts.append("[" + core_addon.getAddonInfo("path") + core_addon.getSetting("anything") + "]")
try:
    xbmcaddon.Addon("script.not.installed")
    facts.append("no error")
except RuntimeError:
    facts.append("unknown add-on refused")
handle = int(sys.argv[1])
for f in facts:
    xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.test/?f=1", xbmcgui.ListItem(f), False)
xbmcplugin.endOfDirectory(handle)
''')
        self.assertEqual([i["label"] for i in out["ir"]["items"]], ["20.5", "3.0.1", "xbmc.addon", "[]", "unknown add-on refused"])

    def test_list_settings(self):
        # EVLC: Settings.getStringList and the other list methods (Otaku reads its filters and its fanart choices with them)
        host = FakeHost()
        out = self.one('''
import sys, xbmcaddon, xbmcgui, xbmcplugin
s = xbmcaddon.Addon().getSettings()
facts = [repr(s.getStringList("filters"))]
s.setStringList("filters", ["a", "b c", "d"])
facts.append(repr(s.getStringList("filters")))
s.setIntList("numbers", [3, 4])
facts.append(repr(s.getIntList("numbers")))
s.setBoolList("flags", [True, False])
facts.append(repr(s.getBoolList("flags")))
s.setNumberList("floats", [1.5, 2])
facts.append(repr(s.getNumberList("floats")))
s.setStringList("filters", [])
facts.append(repr(s.getStringList("filters")) + repr(s.getStringList("never.set")))
handle = int(sys.argv[1])
for f in facts:
    xbmcplugin.addDirectoryItem(handle, "plugin://plugin.video.test/?f=1", xbmcgui.ListItem(f), False)
xbmcplugin.endOfDirectory(handle)
''', settings={"filters": "x|y"}, host=host)
        self.assertEqual([i["label"] for i in out["ir"]["items"]],
                         ["['x', 'y']", "['a', 'b c', 'd']", "[3, 4]", "[True, False]", "[1.5, 2.0]", "[][]"])
        sent = [a for (op, a) in host.calls if op == "setting_set" and a["key"] == "filters"]
        # EVLC: a list is written with "," now and read with "," or "|" (commit 2f8eb2e). Otaku declares <delimiter>,</delimiter> for its lists,
        # but Kodi's own default is "|" (xbmc/settings/lib/Setting.h) and every setting may name its own delimiter in settings.xml: reading it
        # from there is still to do.
        self.assertEqual([a["value"] for a in sent], ["a,b c,d", ""])

    def test_install_shim_seeds_db_and_patches_database_get_info(self):
        import kodi_shim

        addon_dir = os.path.join(self.tmp, "addons", "plugin.video.otaku")
        data_dir = os.path.join(self.tmp, "data", "plugin.video.otaku")
        os.makedirs(addon_dir, exist_ok=True)
        settings_path = os.path.join(self.tmp, "settings.json")
        with open(settings_path, "w", encoding="utf-8") as f:
            json.dump({"simkl.enabled": "true"}, f)

        fake_db = type(sys)("resources.lib.ui.database")
        fake_db.get_info = lambda name: None
        sys.modules["resources.lib.ui.database"] = fake_db
        self.addCleanup(lambda: sys.modules.pop("resources.lib.ui.database", None))

        state = kodi_shim.install_shim(
            "plugin.video.otaku",
            addon_dir,
            data_dir,
            settings_json=settings_path,
        )

        info = sys.modules["resources.lib.ui.database"].get_info("Simkl")
        self.assertIsInstance(info, dict)
        self.assertEqual(info["client_id"], "")
        self.assertIn("Simkl", state["get_info_fallbacks"])
        self.assertTrue(os.path.isfile(state["db_path"]))

    def test_simkl_api_info_fallback_is_subscriptable(self):
        out = self.one('''
import sys, xbmcgui, xbmcplugin
import kodi_shim
try:
    import types
    db = types.ModuleType("resources.lib.ui.database")
    db.get_info = lambda name: None
    sys.modules["resources.lib.ui.database"] = db
    kodi_shim.patch_database_module(db)
    info = db.get_info("Simkl")
    label = info["client_id"] if isinstance(info, dict) else "MISSING"
except Exception as exc:
    label = f"ERR:{type(exc).__name__}:{exc}"
xbmcplugin.addDirectoryItem(int(sys.argv[1]), "plugin://a/", xbmcgui.ListItem(label), True)
xbmcplugin.endOfDirectory(int(sys.argv[1]))
''')
        self.assertEqual(out["ir"]["items"][0]["label"], "")

if __name__ == "__main__":
    unittest.main(verbosity=1)
