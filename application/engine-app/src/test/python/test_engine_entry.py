# EVLC: add-on engine. Tests of the engine's Python entry (evlc_kodi.engine) with the real demo add-on of the engine app (assets/demo-addon),
# the way the Java side calls it: request text in, result text out, questions to EVLC through a bridge. Run with Python 3.11 and 3.13:
#   python3.13 -I application/engine-app/src/test/python/test_engine_entry.py
import json
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))
DEMO = os.path.abspath(os.path.join(HERE, "..", "..", "main", "assets", "demo-addon", "plugin.video.evlc.demo"))
DEMO_ID = "plugin.video.evlc.demo"

from evlc_kodi import engine  # noqa: E402


class FakeBridge:
    """The Java side as the tests need it: hostCall(op, argsJson) gives back text. A dialog is answered from `answers` by its type."""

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


class EngineEntryTest(unittest.TestCase):
    def setUp(self):
        self.files = tempfile.mkdtemp(prefix="evlc-engine-test-")
        self.addCleanup(shutil.rmtree, self.files, True)
        shutil.copytree(DEMO, os.path.join(self.files, "addons", DEMO_ID))
        self.before = set(sys.modules)

    def request(self, url, addons=None):
        a = {"name": "EVLC demo add-on", "version": "1.0.0", "entry": "default.py", "settings": {}, "strings": {}, "info": {"author": "EVLC"}}
        return json.dumps({"url": url, "handle": 1, "addon": DEMO_ID, "addons": addons if addons is not None else {DEMO_ID: a}})

    def run_url(self, query="", bridge=None):
        out = json.loads(engine.run(self.request("plugin://" + DEMO_ID + "/" + query), self.files, bridge or FakeBridge()))
        self.assertEqual(sorted(out), ["ir", "log"])
        return out

    def test_root(self):
        ir = self.run_url()["ir"]
        self.assertEqual(ir["kind"], "listing")
        self.assertEqual(len(ir["items"]), 8)
        self.assertEqual([i["label"][0] for i in ir["items"]], list("12345678"))
        self.assertEqual([i["folder"] for i in ir["items"]], [True, True, False, True, True, True, True, True])
        self.assertTrue(ir["items"][2]["playable"])
        self.assertTrue(all(i["path"].startswith("plugin://" + DEMO_ID + "/?action=") for i in ir["items"]))

    def test_list_with_details(self):
        out = self.run_url("?action=list")
        ir = out["ir"]
        self.assertEqual(ir["content"], "movies")
        self.assertEqual(ir["sort"], ["title", "video_year"])
        self.assertEqual([i["info"]["year"] for i in ir["items"]], list(range(2001, 2009)))
        first = ir["items"][0]
        self.assertEqual(first["art"]["thumb"], "https://example.com/art/1.png")
        self.assertEqual(first["art"]["fanart"], "addon://" + DEMO_ID + "/fanart.jpg")
        self.assertEqual(first["info"]["genre"], "Demo, Test")
        self.assertEqual(first["info"]["mediatype"], "movie")
        self.assertTrue(first["playable"])
        self.assertEqual(out["log"][0][1], "EVLC demo add-on: action list")

    def test_questions_go_to_evlc_and_the_answers_come_back(self):
        bridge = FakeBridge({"yesno": True, "select": 1, "input": "h\u00e9llo"})
        ir = self.run_url("?action=ask", bridge)["ir"]
        self.assertEqual([c[0] for c in bridge.calls], ["dialog", "dialog", "dialog"])
        self.assertEqual([c[1]["message"]["type"] for c in bridge.calls], ["yesno", "select", "input"])
        self.assertEqual([c[1]["addon"] for c in bridge.calls], [DEMO_ID] * 3)
        self.assertEqual([i["label"] for i in ir["items"]], ["You answered: yes", "You picked: Green", "You typed: h\u00e9llo"])

    def test_cancelled_questions(self):
        ir = self.run_url("?action=ask")["ir"]
        self.assertEqual([i["label"] for i in ir["items"]], ["You answered: no or cancelled", "You picked: nothing", "You typed: nothing"])

    def test_stream_with_headers_and_subtitles(self):
        ir = self.run_url("?action=play&n=3")["ir"]
        self.assertEqual(ir["kind"], "resolve")
        self.assertEqual(ir["url"], "https://example.com/media/test-3.mp4")
        self.assertEqual(ir["headers"], {"User-Agent": "EVLC-demo", "Referer": "https://example.com/"})
        self.assertEqual(ir["subtitles"], ["https://example.com/media/test-3.srt"])

    def test_progress_bar(self):
        bridge = FakeBridge()
        ir = self.run_url("?action=progress", bridge)["ir"]
        calls = [c[1] for c in bridge.calls if c[0] == "progress"]
        self.assertEqual([c["action"] for c in calls], ["create"] + ["update"] * 5 + ["close"])
        self.assertEqual([c["percent"] for c in calls if c["action"] == "update"], [20, 40, 60, 80, 100])
        self.assertEqual(ir["items"][0]["label"], "The progress bar counted to 5")

    def test_reach(self):
        ir = self.run_url("?action=reach")["ir"]
        self.assertEqual(len(ir["items"]), 6)
        self.assertEqual(ir["items"][-1]["label"], "xbmcvfs.exists('/sdcard')")
        self.assertEqual(ir["items"][-1]["label2"], "False")

    def test_error_and_window(self):
        err = self.run_url("?action=error")["ir"]
        self.assertEqual(err["kind"], "error")
        self.assertIn("ZeroDivisionError", err["message"])
        self.assertIn("<" + DEMO_ID + ">/default.py", err["detail"])
        win = self.run_url("?action=window")["ir"]
        self.assertEqual(win["kind"], "error")
        self.assertIn("does not have yet", win["message"])

    def test_unknown_action_is_a_failed_listing(self):
        ir = self.run_url("?action=nonsense")["ir"]
        self.assertEqual(ir["kind"], "listing")
        self.assertFalse(ir["succeeded"])

    def test_the_engine_makes_the_folders(self):
        self.run_url()
        for sub in ("userdata/" + DEMO_ID, "home", "temp"):
            self.assertTrue(os.path.isdir(os.path.join(self.files, *sub.split("/"))), sub)

    def test_bad_requests_are_answered_with_an_error(self):
        for bad in ("{not json", "[]", json.dumps({"url": "plugin://x/", "handle": 1, "addon": "x"})):
            ir = json.loads(engine.run(bad, self.files, FakeBridge()))["ir"]
            self.assertEqual(ir["kind"], "error", bad)
        for evil in ("../x", "a/b", "", ".hidden/..", "x\\y"):
            ir = json.loads(engine.run(self.request("plugin://x/", {evil: {"name": "x"}}), self.files, FakeBridge()))["ir"]
            self.assertEqual(ir["kind"], "error", evil)
            self.assertIn("not valid", ir["message"])
        self.assertEqual(os.listdir(self.files), ["addons"], "nothing was made outside the add-on folders")

    def test_paths_in_the_request_are_ignored(self):
        a = {"name": "x", "version": "1", "entry": "default.py", "path": "/etc", "profile": "/etc", "settings": {}, "strings": {}, "info": {}}
        ir = json.loads(engine.run(self.request("plugin://" + DEMO_ID + "/", {DEMO_ID: a}), self.files, FakeBridge()))["ir"]
        self.assertEqual(ir["kind"], "listing")


if __name__ == "__main__":
    unittest.main()
