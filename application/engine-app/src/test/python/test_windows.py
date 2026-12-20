# EVLC: add-on engine. Tests of the windows that an add-on draws itself (evlc_kodi.windows, xbmcgui.Window*, xbmcgui.Control*): the add-ons here are
# a few lines written for the test, and the "app" is a script that answers the host call "window". No add-on from outside is run.
# Run with Python 3.11 and 3.13 (the two versions the engine uses):
#   python3.13 -I application/engine-app/src/test/python/test_windows.py
import json
import os
import shutil
import sys
import tempfile
import threading
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import core, runner, windows  # noqa: E402

SKIN = """<?xml version="1.0" encoding="UTF-8"?>
<window>
  <controls>
    <control type="list" id="1000"><itemlayout/></control>
    <control type="button" id="15"><label>$LOCALIZE[30000]</label></control>
    <control type="button" id="4001"><label>Cancel</label></control>
    <control type="progress" id="3014"/>
    <control type="label" id="2000"/>
    <control type="textbox" id="2001"/>
    <control type="image" id="9"/>
    <control type="radiobutton" id="77"><label>Auto</label></control>
  </controls>
</window>
"""


class ScriptHost(core.Host):
    """The app as the tests need it: it answers the host call "window" from a script and records what it was told."""

    def __init__(self, script=None, shown=True):
        self.script = list(script or [])   # one entry per sync: a list of events, a dict (the whole answer) or a function(args) -> either
        self.shown = shown
        self.calls = []
        self.opened = []
        self.closed = []
        self.states = []    # every state that was sent, open first
        self.syncs = 0

    def call(self, op, args):
        self.calls.append((op, args))
        if op == "dialog":
            return {"result": None}
        if op == "progress":
            return {"canceled": False}
        if op != "window":
            return None
        action = args["action"]
        if action == "open":
            self.opened.append(args)
            self.states.append(args["state"])
            return {"shown": True} if self.shown else None
        if action == "close":
            self.closed.append(args["window"])
            return {}
        if action == "state":
            self.states.append(args["state"])
            return {}
        self.syncs += 1
        if "state" in args:
            self.states.append(args["state"])
        if not self.script:
            return {"closed": True}   # nobody is left: a test that waits for more than it scripted ends here instead of looping for ever
        nxt = self.script.pop(0)
        if callable(nxt):
            nxt = nxt(args)
        return nxt if isinstance(nxt, dict) else {"events": nxt}


class WindowTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="evlc-window-test-")
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def run_code(self, code, host, skin=SKIN, extra=None):
        files = {"default.py": code}
        if skin is not None:
            files["resources/skins/Default/1080i/source_select.xml"] = skin
            files["resources/skins/Default/1080i/resolver.xml"] = skin
            files["resources/skins/Default/1080i/progress_dialog.xml"] = skin
        files.update(extra or {})
        path = os.path.join(self.tmp, "addons", "plugin.video.test")
        profile = os.path.join(self.tmp, "data", "plugin.video.test")
        os.makedirs(profile, exist_ok=True)
        for name, text in files.items():
            full = os.path.join(path, *name.split("/"))
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8") as f:
                f.write(text)
        addon = {"name": "t", "version": "1.0.0", "path": path, "profile": profile, "entry": "default.py", "settings": {},
                 "strings": {"30000": "Hello"}, "info": {}}
        os.makedirs(os.path.join(self.tmp, "home"), exist_ok=True)
        os.makedirs(os.path.join(self.tmp, "temp"), exist_ok=True)
        request = {"url": "plugin://plugin.video.test/", "handle": 1, "addon": "plugin.video.test", "addons": {"plugin.video.test": addon},
                   "roots": {"home": os.path.join(self.tmp, "home"), "temp": os.path.join(self.tmp, "temp")}}
        return runner.run_plugin(request, host)

    def notes(self, out):
        """What the add-on told the log as JSON ("note:" lines)."""
        return [json.loads(t[5:]) for _, t in out["log"] if t.startswith("note:")]

    # ------------------------------------------------------------------ a window with a list, a button and a pick (the source select of Otaku)
    SELECT = '''
import json, sys, xbmc, xbmcgui, xbmcplugin, xbmcaddon
PATH = xbmcaddon.Addon().getAddonInfo("path")

class Select(xbmcgui.WindowXMLDialog):
    def __init__(self, xml, path, sources):
        super().__init__(xml, path)
        self.sources = sources
        self.view = "both"
        self.picked = None
    def onInit(self):
        self.lst = self.getControl(1000)
        self.fill()
        self.setFocusId(1000)
        self.setProperty("release_title", "Tokyo [COLOR red]Ghoul[/COLOR]")
        self.setProperty("item.art.thumb", "http://x/y.png")
    def fill(self):
        self.lst.reset()
        for s in self.sources:
            li = xbmcgui.ListItem(s["title"], offscreen=True)
            li.setProperties({"quality": s["q"], "provider": s["p"]})
            self.lst.addItem(li)
    def onClick(self, cid):
        if cid == 15:
            self.view = "cached"
            self.getControl(15).setLabel("View Uncached")
            self.sources = self.sources[:1]
            self.fill()
    def onAction(self, action):
        aid = action.getId()
        if aid in (92, 10):
            self.picked = False
            self.close()
        if aid in (7, 100) and self.getFocusId() == 1000:
            self.picked = self.lst.getSelectedPosition()
            self.close()

w = Select("source_select.xml", PATH, [{"title": "A", "q": "1080", "p": "nyaa"}, {"title": "B", "q": "720", "p": "sukebei"}])
w.doModal()
xbmcplugin.addDirectoryItem(1, "plugin://x/", xbmcgui.ListItem("picked %s view %s" % (w.picked, w.view)), True)
xbmcplugin.endOfDirectory(1)
'''

    def test_list_and_button_and_pick(self):
        host = ScriptHost([[{"type": "click", "id": 15}],
                           [{"type": "click", "id": 1000, "position": 0}, {"type": "action", "id": 7, "control": 1000, "position": 0}]])
        out = self.run_code(self.SELECT, host)
        self.assertEqual(out["ir"]["kind"], "listing", out)
        self.assertEqual(out["ir"]["items"][0]["label"], "picked 0 view cached")
        opened = host.opened[0]
        self.assertEqual(opened["addon"], "plugin.video.test")
        self.assertEqual(opened["state"]["title"], "Source select")
        # what the app shows: the window properties (markup dropped, no pictures), the list with its items and properties, the buttons
        self.assertEqual(host.states[0]["props"], {})   # the window is shown first, onInit runs after that
        first = next(s for s in host.states if s["props"])
        self.assertEqual(first["props"], {"release_title": "Tokyo Ghoul"})
        by_id = {c["id"]: c for c in first["controls"]}
        self.assertEqual(by_id[15], {"id": 15, "type": "button", "label": "Hello"})
        self.assertEqual(by_id[4001]["label"], "Cancel")
        self.assertEqual([i["label"] for i in by_id[1000]["items"]], ["A", "B"])
        self.assertEqual(by_id[1000]["items"][0]["props"], {"quality": "1080", "provider": "nyaa"})
        self.assertNotIn(9, by_id)      # a picture is not shown
        self.assertNotIn(3014, by_id)   # a progress bar nobody touched is not shown
        # the state that follows the click on the button has the new label and the shorter list
        after = host.states[-1]
        by_id = {c["id"]: c for c in after["controls"]}
        self.assertEqual(by_id[15]["label"], "View Uncached")
        self.assertEqual(len(by_id[1000]["items"]), 1)
        self.assertEqual(host.closed, [opened["window"]])

    def test_back_action_cancels_the_pick(self):
        out = self.run_code(self.SELECT, ScriptHost([[{"type": "action", "id": 92}]]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked False view both")

    def test_the_second_item_is_picked_when_the_person_taps_it(self):
        out = self.run_code(self.SELECT, ScriptHost([[{"type": "click", "id": 1000, "position": 1}, {"type": "action", "id": 7, "control": 1000, "position": 1}]]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked 1 view both")

    def test_an_action_without_the_list_in_focus_does_not_pick(self):
        # onAction(7) while another control has the focus: the add-on's own test (getFocusId() == 1000) fails, so nothing is picked
        out = self.run_code(self.SELECT, ScriptHost([[{"type": "click", "id": 15}, {"type": "action", "id": 7}], [{"type": "action", "id": 92}]]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked False view cached")

    def test_the_person_leaves_the_dialog(self):
        out = self.run_code(self.SELECT, ScriptHost([{"closed": True}]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked False view both")

    def test_garbage_from_the_app_is_ignored(self):
        garbage = ["x", 5, None, {"type": "click", "id": True}, {"type": "click", "id": "1000"}, {"type": "action", "id": "7", "control": 1000},
                   {"type": "nothing", "id": 3}, {"type": "click", "id": -4}, {"type": "action", "id": True}, {"type": "click", "id": 1000, "position": -1}]
        out = self.run_code(self.SELECT, ScriptHost([garbage, [{"type": "action", "id": 92}]]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked False view both")

    def test_a_position_out_of_range_is_ignored_but_the_action_arrives(self):
        out = self.run_code(self.SELECT, ScriptHost([[{"type": "action", "id": 7, "control": 1000, "position": 10 ** 9}]]))
        self.assertEqual(out["ir"]["items"][0]["label"], "picked 0 view both")

    def test_a_busy_add_on_still_shows_progress(self):
        # no sleep, no wait: the add-on only changes controls; the app hears about it (at most every PUSH_GAP seconds) without a pump
        code = '''
import time, xbmcgui
class W(xbmcgui.WindowXMLDialog):
    def onInit(self):
        end = time.time() + 1.0
        i = 0
        while time.time() < end:
            self.getControl(3014).setPercent(i % 100)
            i += 1
            time.sleep(0.01)
        self.close()
W("resolver.xml", __import__("xbmcaddon").Addon().getAddonInfo("path")).doModal()
'''
        host = ScriptHost()
        self.run_code(code, host)
        pushes = [c for c in host.calls if c[0] == "window" and c[1]["action"] == "state"]
        self.assertGreaterEqual(len(pushes), 2)
        self.assertLessEqual(len(pushes), 5)   # about one in 0.3 s, not one per change

    def test_events_beyond_the_limit_are_dropped(self):
        events = [{"type": "click", "id": 15}] * (windows.MAX_EVENTS + 20) + [{"type": "action", "id": 92}]
        counted = []
        code = self.SELECT.replace("def onClick(self, cid):", "def onClick(self, cid):\n        xbmc.log('note:1')")
        host = ScriptHost([events, [{"type": "action", "id": 92}]])
        out = self.run_code(code, host)
        self.assertEqual(len([1 for _, t in out["log"] if t == "note:1"]), windows.MAX_EVENTS)
        self.assertEqual(out["ir"]["items"][0]["label"], "picked False view cached")

    # ------------------------------------------------------------------ a window inside a window, a wait that can be cancelled (Otaku's resolver)
    def test_a_window_opened_from_a_callback_and_cancelled_while_it_waits(self):
        code = self.SELECT.replace('''            self.picked = self.lst.getSelectedPosition()
            self.close()''', '''            self.picked = self.lst.getSelectedPosition()
            r = Resolver("resolver.xml", PATH)
            r.doModal()
            xbmc.log("note:" + json.dumps({"canceled": r.canceled, "steps": r.steps}))
            self.close()''').replace("w = Select(", '''class Resolver(xbmcgui.WindowXMLDialog):
    def __init__(self, xml, path):
        super().__init__(xml, path)
        self.canceled = False
        self.steps = 0
    def onInit(self):
        for i in range(40):
            if self.canceled:
                break
            self.getControl(3014).setPercent(i * 2)
            self.getControl(2000).setLabel("step %d" % i)
            xbmc.sleep(50)
            self.steps += 1
        self.close()
    def onAction(self, action):
        if action.getId() in (92, 10):
            self.canceled = True

w = Select(''')
        host = ScriptHost([[{"type": "action", "id": 7, "control": 1000, "position": 0}], [], [], [{"type": "action", "id": 92}]])
        out = self.run_code(code, host)
        self.assertEqual(out["ir"]["kind"], "listing", out)
        note = self.notes(out)[0]
        self.assertTrue(note["canceled"])
        self.assertLess(note["steps"], 40)
        self.assertEqual(len(host.opened), 2)
        resolver_state = host.opened[1]["state"]
        self.assertEqual(host.opened[1]["state"]["title"], "Resolver")
        self.assertIn(4001, [c["id"] for c in resolver_state["controls"]])   # the skin's own buttons are there from the start
        # the progress bar and the label that the add-on set while it waited went over
        sent = [{c["id"]: c for c in s["controls"]} for s in host.states]
        self.assertTrue(any(3014 in s and s[3014]["percent"] > 0 for s in sent))
        self.assertTrue(any(2000 in s and s[2000]["label"].startswith("step ") for s in sent))
        # both windows were closed, the top one first
        self.assertEqual(host.closed, [host.opened[1]["window"], host.opened[0]["window"]])

    def test_properties_belong_to_their_window(self):
        code = '''
import json, xbmc, xbmcgui
a = xbmcgui.WindowXMLDialog("resolver.xml", "/x")
b = xbmcgui.WindowXMLDialog("resolver.xml", "/x")
a.setProperty("k", "A")
b.setProperty("k", "B")
home = xbmcgui.Window(10000)
home.setProperty("shared", "yes")
xbmc.log("note:" + json.dumps([a.getProperty("k"), b.getProperty("k"), xbmcgui.Window(10000).getProperty("shared"), a.getProperty("shared")]))
a.clearProperty("k")
xbmc.log("note:" + json.dumps([a.getProperty("k"), b.getProperty("k")]))
'''
        out = self.run_code(code, ScriptHost())
        self.assertEqual(self.notes(out), [["A", "B", "yes", ""], ["", "B"]])

    # ------------------------------------------------------------------ a window that is shown, not run modally (the sign-in dialog of Real-Debrid)
    def test_show_runs_oninit_while_the_add_on_waits(self):
        code = '''
import json, xbmc, xbmcgui
class P(xbmcgui.WindowXMLDialog):
    def __init__(self, xml, path):
        super().__init__(xml, path)
        self.inited = False
        self.clicked = []
        self.cancelled = False
    def onInit(self):
        self.inited = True
        self.getControl(2000).setLabel("code ABCD")
        self.getControl(3014).setPercent(10)
    def onClick(self, cid):
        self.clicked.append(cid)
        if cid == 4001:
            self.cancelled = True
p = P("progress_dialog.xml", "/x")
p.show()
before = p.inited
for i in range(20):
    if p.cancelled:
        break
    xbmc.sleep(200)
p.close()
xbmc.log("note:" + json.dumps({"before": before, "after": p.inited, "clicked": p.clicked, "cancelled": p.cancelled}))
'''
        host = ScriptHost([[], [{"type": "click", "id": 4001}]])
        out = self.run_code(code, host)
        self.assertEqual(self.notes(out), [{"before": False, "after": True, "clicked": [4001], "cancelled": True}])
        self.assertEqual(len(host.closed), 1)
        sent = [{c["id"]: c for c in s["controls"]} for s in host.states]
        self.assertTrue(any(2000 in s and s[2000]["label"] == "code ABCD" for s in sent))

    def test_a_window_left_open_is_closed_at_the_end_of_the_run(self):
        out = self.run_code("import xbmcgui\nxbmcgui.WindowXMLDialog('resolver.xml', '/x').show()\n", ScriptHost())
        self.assertEqual(out["ir"]["kind"], "error")   # the add-on returned nothing
        host = ScriptHost()
        self.run_code("import xbmcgui\nxbmcgui.WindowXMLDialog('resolver.xml', '/x').show()\n", host)
        self.assertEqual(len(host.opened), 1)
        self.assertEqual(host.closed, [host.opened[0]["window"]])

    # ------------------------------------------------------------------ no app that can show a window
    def test_headless_window_that_closes_itself(self):
        code = '''
import xbmcgui, xbmcplugin
class Wait(xbmcgui.WindowXMLDialog):
    def onInit(self):
        self.setProperty("x", "1")
        self.close()
w = Wait("resolver.xml", "/x")
w.doModal()
xbmcplugin.addDirectoryItem(1, "plugin://x/", xbmcgui.ListItem("went on"), True)
xbmcplugin.endOfDirectory(1)
'''
        host = ScriptHost(shown=False)
        out = self.run_code(code, host)
        self.assertEqual(out["ir"]["items"][0]["label"], "went on")
        self.assertEqual(host.syncs, 0)
        self.assertEqual(host.closed, [])

    def test_headless_window_that_waits_for_a_person_is_a_clear_error(self):
        out = self.run_code("import xbmcgui\nxbmcgui.WindowXMLDialog('resolver.xml', '/x').doModal()\n", ScriptHost(shown=False))
        self.assertEqual(out["ir"]["kind"], "error")
        self.assertIn("does not have", out["ir"]["message"])
        self.assertIn("waits for the person", out["ir"]["message"])

    def test_headless_show_runs_oninit_at_once(self):
        code = "import json, xbmc, xbmcgui\nclass W(xbmcgui.WindowXMLDialog):\n    def onInit(self):\n        xbmc.log('note:1')\nW('resolver.xml','/x').show()\n"
        out = self.run_code(code, ScriptHost(shown=False))
        self.assertEqual(self.notes(out), [1])

    # ------------------------------------------------------------------ the skin file
    def test_skin_with_a_document_type_is_not_read_but_the_window_still_works(self):
        skin = '<?xml version="1.0"?>\n%s<window><controls><control type="button" id="15"><label>Go</label></control><control type="list" id="1000"/></controls></window>'
        bad = skin % '<!DOCTYPE window [<!ENTITY a "aaaa"><!ENTITY b "&a;&a;&a;&a;">]>\n'
        code = '''
import json, xbmc, xbmcgui, xbmcaddon
class W(xbmcgui.WindowXMLDialog):
    def onInit(self):
        self.getControl(1000).addItem(xbmcgui.ListItem("one"))
        xbmc.log("note:" + json.dumps(type(self.getControl(1000)).__name__))
        self.close()
W("source_select.xml", xbmcaddon.Addon().getAddonInfo("path")).doModal()
'''
        refused = ScriptHost()
        out = self.run_code(code, refused, skin=bad)
        self.assertEqual(refused.states[0]["controls"], [])           # the skin was not read: its button is not known
        self.assertEqual(self.notes(out), ["Control"])                 # and the control is a plain one that does what it is asked
        read = ScriptHost()
        out = self.run_code(code, read, skin=skin % "")
        self.assertEqual(read.states[0]["controls"], [{"id": 15, "type": "button", "label": "Go"}])
        self.assertEqual(self.notes(out), ["ControlList"])
        self.assertEqual(windows.parse_skin(core.Context(core.NullHost(), {"addon": "a", "addons": {}}), bad.encode()), {})

    def test_parse_skin_reads_ids_types_and_labels(self):
        ctx = core.Context(core.NullHost(), {"addon": "a", "addons": {"a": {"strings": {"30000": "Hello"}}}})
        got = windows.parse_skin(ctx, SKIN.encode())
        self.assertEqual(got[1000], ("list", ""))
        self.assertEqual(got[15], ("button", "Hello"))
        self.assertEqual(got[3014][0], "progress")
        self.assertEqual(got[77], ("radiobutton", "Auto"))
        self.assertEqual(windows.parse_skin(ctx, b"<window><control type='button' id='x'/><control type='label'/></window>"), {})
        self.assertEqual(windows.parse_skin(ctx, b"not xml"), {})
        dynamic = windows.parse_skin(ctx, b"<window><control type='button' id='3'><label>$INFO[Window.Property(a)]</label></control></window>")
        self.assertEqual(dynamic[3], ("button", ""))

    def test_a_skin_outside_the_add_on_is_not_read(self):
        ctx = core.Context(core.NullHost(), {"addon": "a", "addons": {"a": {"path": os.path.join(self.tmp, "addons", "a")}},
                                             "roots": {"home": os.path.join(self.tmp, "home"), "temp": os.path.join(self.tmp, "temp")}})
        self.assertEqual(windows.load_skin(ctx, "/etc", "Default", "720p", "passwd"), {})
        self.assertEqual(windows.load_skin(ctx, self.tmp, "../..", "720p", "../x.xml"), {})
        self.assertEqual(windows.load_skin(ctx, "special://nothing", "Default", "720p", "x.xml"), {})

    # ------------------------------------------------------------------ the controls
    def test_the_controls_do_what_kodi_controls_do(self):
        code = '''
import json, xbmc, xbmcgui
w = xbmcgui.WindowXMLDialog("source_select.xml", __import__("xbmcaddon").Addon().getAddonInfo("path"))
lst = w.getControl(1000)
lst.addItem(xbmcgui.ListItem("a"))
lst.addItems([xbmcgui.ListItem("b"), xbmcgui.ListItem("c")])
lst.addItem("plain text")
first = [lst.size(), lst.getSelectedPosition(), lst.getListItem(1).getLabel(), lst.getListItem(3).getLabel()]
lst.selectItem(2)
second = [lst.getSelectedPosition(), lst.getSelectedItem().getLabel()]
lst.removeItem(0)
third = [lst.size(), lst.getSelectedPosition()]
lst.reset()
fourth = [lst.size(), lst.getSelectedPosition(), lst.getSelectedItem().getLabel()]
try:
    lst.getListItem(5)
    error = "none"
except IndexError:
    error = "index"
bar = w.getControl(3014)
bar.setPercent(150); high = bar.getPercent()
bar.setPercent(-3); low = bar.getPercent()
bar.setPercent("x"); bad = bar.getPercent()
label = w.getControl(2000)
label.setLabel("hi", label2="there")
box = w.getControl(2001)
box.setText("text")
radio = w.getControl(77)
radio.setSelected(True)
button = w.getControl(15)
other = w.getControl(12345)
other.addItem(xbmcgui.ListItem("morphs into a list"))
same = w.getControl(1000) is lst
xbmc.log("note:" + json.dumps({"first": first, "second": second, "third": third, "fourth": fourth, "error": error, "bar": [high, low, bad],
    "label": [label.getLabel(), label.getLabel2()], "text": box.getText(), "radio": radio.isSelected(), "button": button.getLabel(),
    "other": other.size(), "same": same, "id": lst.getId(), "types": [type(c).__name__ for c in (lst, bar, label, box, radio, button)]}))
c = xbmcgui.ControlLabel(0, 0, 100, 20, "made in code")
b = xbmcgui.ControlButton(0, 0, 100, 20, "press")
img = xbmcgui.ControlImage(0, 0, 10, 10, "x.png")
d = xbmcgui.WindowDialog()
d.addControls([c, b, img])
ids = [c.getId(), b.getId(), img.getId()]
xbmc.log("note:" + json.dumps({"label": c.getLabel(), "button": b.getLabel(), "ids": ids, "unique": len(set(ids)) == 3, "found": d.getControl(b.getId()) is b,
    "ignored": c.setAnimations([("x", "y")]) is None and b.setNavigation(1, 2, 3, 4) is None}))
'''
        out = self.run_code(code, ScriptHost())
        a, b = self.notes(out)
        self.assertEqual(a["first"], [4, 0, "b", "plain text"])
        self.assertEqual(a["second"], [2, "c"])
        self.assertEqual(a["third"], [3, 2])
        self.assertEqual(a["fourth"], [0, -1, ""])
        self.assertEqual(a["error"], "index")
        self.assertEqual(a["bar"], [100.0, 0.0, 0.0])
        self.assertEqual(a["label"], ["hi", "there"])
        self.assertEqual(a["text"], "text")
        self.assertTrue(a["radio"])
        self.assertEqual(a["button"], "")
        self.assertEqual(a["other"], 1)
        self.assertTrue(a["same"])
        self.assertEqual(a["id"], 1000)
        self.assertEqual(a["types"], ["ControlList", "ControlProgress", "ControlLabel", "ControlTextBox", "ControlRadioButton", "ControlButton"])
        self.assertEqual((b["label"], b["button"]), ("made in code", "press"))
        self.assertTrue(b["unique"] and b["found"] and b["ignored"])

    def test_a_subclass_that_never_calls_the_base_class_still_works(self):
        code = '''
import json, xbmc, xbmcgui
class W(xbmcgui.WindowXMLDialog):
    def __init__(self):
        self.mine = 1
class C(xbmcgui.ControlButton):
    def __init__(self):
        self.mine = 2
w = W()
w.setProperty("a", "b")
w.getControl(15).setLabel("x")
c = C()
xbmc.log("note:" + json.dumps([w.getProperty("a"), w.getControl(15).getLabel(), c.getLabel(), c.getId(), w.getFocusId()]))
w.setFocusId(15)
xbmc.log("note:" + json.dumps([w.getFocusId(), w.getFocus().getId()]))
'''
        out = self.run_code(code, ScriptHost())
        self.assertEqual(self.notes(out), [["b", "x", "", 0, 0], [15, 15]])

    def test_a_control_changed_from_another_thread_reaches_the_app(self):
        code = '''
import threading, xbmc, xbmcgui
class W(xbmcgui.WindowXMLDialog):
    def onInit(self):
        t = threading.Thread(target=self.work)
        t.start()
        for i in range(30):
            xbmc.sleep(300)
            if self.done:
                break
        t.join()
        self.close()
    done = False
    def work(self):
        for i in range(5):
            self.getControl(3014).setPercent(i * 25)
            self.getControl(2000).setLabel("worker %d" % i)
            xbmc.sleep(20)
        self.done = True
W("resolver.xml", __import__("xbmcaddon").Addon().getAddonInfo("path")).doModal()
'''
        host = ScriptHost([[], [], [], [], [], []])
        self.run_code(code, host)
        sent = [{c["id"]: c for c in s["controls"]} for s in host.states]
        self.assertTrue(any(2000 in s and s[2000]["label"].startswith("worker") for s in sent))

    def test_an_error_in_a_callback_is_logged_and_the_run_goes_on(self):
        code = self.SELECT.replace("    def onClick(self, cid):", "    def onClick(self, cid):\n        raise KeyError('boom')\n    def old(self, cid):")
        out = self.run_code(code, ScriptHost([[{"type": "click", "id": 15}], [{"type": "action", "id": 92}]]))
        self.assertEqual(out["ir"]["kind"], "listing")
        self.assertTrue(any("error in onClick: KeyError" in t for _, t in out["log"]))

    # ------------------------------------------------------------------ playback: the stream goes to EVLC's player, the add-on is told that its player started
    def test_a_resolved_stream_tells_the_monitors_that_playback_started(self):
        code = '''
import json, time, xbmc, xbmcgui, xbmcplugin

class M(xbmc.Monitor):
    def __init__(self):
        super().__init__()
        self.playing = False
        self.seen = []
    def onNotification(self, sender, method, data):
        self.seen.append(method)
        if method == "Player.OnAVStart":
            self.playing = True

li = xbmcgui.ListItem("Stream", path="https://example.com/v.m3u8|User-Agent=x")
xbmcplugin.setResolvedUrl(1, True, li)
m = M()
started = time.time()
for _ in range(30):
    if m.waitForAbort(1) or m.abortRequested():
        break
    if m.playing:
        break
xbmc.log("note:" + json.dumps({"playing": m.playing, "fast": time.time() - started < 3, "seen": m.seen,
                                "plugin": xbmc.getInfoLabel("Container.PluginName")}))
'''
        out = self.run_code(code, ScriptHost())
        self.assertEqual(out["ir"]["kind"], "resolve")
        self.assertEqual(out["ir"]["url"], "https://example.com/v.m3u8")
        self.assertEqual(out["ir"]["headers"], {"User-Agent": "x"})
        note = self.notes(out)[0]
        self.assertTrue(note["playing"])
        self.assertTrue(note["fast"])
        self.assertEqual(note["seen"], ["Player.OnPlay", "Player.OnAVStart"])
        self.assertEqual(note["plugin"], "plugin.video.test")

    def test_player_play_tells_the_monitors_too(self):
        code = '''
import xbmc, xbmcgui
class M(xbmc.Monitor):
    def __init__(self):
        self.playing = False
    def onNotification(self, sender, method, data):
        if method == "Player.OnAVStart":
            self.playing = True
pl = xbmc.PlayList(xbmc.PLAYLIST_VIDEO)
pl.clear()
li = xbmcgui.ListItem("S", path="https://example.com/a.mp4")
pl.add("https://example.com/a.mp4", li)
xbmc.Player().play(pl, li)
m = M()
m.waitForAbort(0.3)
xbmc.log("note:" + str(m.playing).lower())
'''
        out = self.run_code(code, ScriptHost())
        self.assertEqual(out["ir"]["kind"], "resolve")
        self.assertEqual(self.notes(out), [True])

    def test_nothing_is_sent_when_no_window_is_open(self):
        host = ScriptHost()
        self.run_code("import xbmc\nxbmc.sleep(30)\nxbmc.Monitor().waitForAbort(0.1)\n", host)
        self.assertEqual([c for c in host.calls if c[0] == "window"], [])

    def test_a_wait_in_another_thread_does_not_take_the_events(self):
        code = '''
import threading, xbmc, xbmcgui
w = xbmcgui.WindowXMLDialog("resolver.xml", "/x")
w.show()
def other():
    xbmc.sleep(300)
t = threading.Thread(target=other); t.start(); t.join()
w.close()
'''
        host = ScriptHost([[{"type": "click", "id": 1}]])
        self.run_code(code, host)
        self.assertEqual(host.syncs, 0)


if __name__ == "__main__":
    unittest.main()
