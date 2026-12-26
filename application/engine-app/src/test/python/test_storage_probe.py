# EVLC: add-on engine. Tests of the storage probe of evlc_engine_spike (what the engine app can see of the phone storage: the folders it can
# list, the files it can see, the files it can open). Run with Python 3.11 and 3.13:
#   python3.13 -I application/engine-app/src/test/python/test_storage_probe.py
import itertools
import os
import shutil
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

import evlc_engine_spike as spike  # noqa: E402


class StorageProbe(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="evlc-probe-test-")
        self.addCleanup(shutil.rmtree, self.root, True)

    def make(self, *paths):
        for p in paths:
            full = os.path.join(self.root, p)
            if p.endswith("/"):
                os.makedirs(full, exist_ok=True)
            else:
                os.makedirs(os.path.dirname(full), exist_ok=True)
                with open(full, "wb") as f:
                    f.write(b"0123456789abcdef-more")

    def test_names_inside_tells_folders_from_files(self):
        self.make("Download/", "readme.txt", "Music/a.mp3")
        text = spike.names_inside(self.root)
        self.assertIn("3 entries (2 folders, 1 files)", text)
        self.assertIn("Download/", text)
        self.assertIn("Music/", text)
        self.assertIn("readme.txt", text)
        self.assertNotIn("readme.txt/", text)

    def test_names_inside_cuts_a_long_list(self):
        for i in range(15):
            self.make("f%02d.txt" % i)
        text = spike.names_inside(self.root, show=4)
        self.assertTrue(text.startswith("15 entries (0 folders, 15 files): f00.txt, f01.txt, f02.txt, f03.txt, ..."), text)

    def test_names_inside_of_an_empty_folder(self):
        self.assertEqual(spike.names_inside(self.root), "0 entries (0 folders, 0 files)")

    def test_the_walk_counts_folders_and_files_down_to_the_levels(self):
        self.make("a/b/c/d/deep.txt", "a/one.txt", "top.txt", "x/")
        w = spike.walk_visible_storage(self.root, levels=3)
        # opened: the base (level 0), a, x (1), b (2), c (3); d is level 4 and is not opened, so deep.txt is not seen
        self.assertEqual((w["folders"], w["files"], w["deepest"], w["refused"], w["stopped"]), (5, 2, 3, 0, False))
        w = spike.walk_visible_storage(self.root, levels=4)
        self.assertEqual((w["folders"], w["files"], w["deepest"]), (6, 3, 4))

    def test_the_sample_holds_the_paths_of_the_files(self):
        self.make("a/one.txt", "top.txt")
        w = spike.walk_visible_storage(self.root)
        self.assertEqual(sorted(w["sample"]), sorted([os.path.join(self.root, "top.txt"), os.path.join(self.root, "a", "one.txt")]))

    def test_a_folder_that_is_refused_is_counted_and_the_walk_goes_on(self):
        self.make("open/f.txt", "closed/g.txt")
        real = os.scandir
        closed = os.path.join(self.root, "closed")

        def scandir(path):
            if path == closed:
                raise PermissionError(13, "denied")
            return real(path)

        with mock.patch("os.scandir", scandir):
            w = spike.walk_visible_storage(self.root)
        self.assertEqual((w["folders"], w["refused"], w["files"]), (2, 1, 1))

    def test_a_base_that_does_not_exist_is_refused(self):
        w = spike.walk_visible_storage(os.path.join(self.root, "nothing"))
        self.assertEqual((w["folders"], w["refused"], w["files"]), (0, 1, 0))

    def test_the_folder_limit_stops_the_walk(self):
        for i in range(10):
            self.make("d%02d/f.txt" % i)
        w = spike.walk_visible_storage(self.root, max_folders=4)
        self.assertEqual(w["folders"], 4)
        self.assertTrue(w["stopped"])

    def test_the_time_limit_stops_the_walk(self):
        self.make("a/f.txt", "b/f.txt")
        with mock.patch("time.time", side_effect=itertools.chain([0.0], itertools.repeat(100.0))):
            w = spike.walk_visible_storage(self.root, seconds=4.0)
        self.assertEqual(w["folders"], 0)
        self.assertTrue(w["stopped"])

    def test_links_are_not_followed(self):
        self.make("real/f.txt")
        try:
            os.symlink(os.path.join(self.root, "real"), os.path.join(self.root, "loop"))
        except (OSError, NotImplementedError):
            self.skipTest("no links here")
        w = spike.walk_visible_storage(self.root)
        self.assertEqual((w["folders"], w["files"]), (2, 1))

    def test_files_are_opened_and_a_refusal_is_told(self):
        self.make("a.txt")
        good = os.path.join(self.root, "a.txt")
        gone = os.path.join(self.root, "gone.txt")
        out = spike.try_read([good, gone])
        self.assertEqual(out[0], "READ 16 bytes of " + good)
        self.assertTrue(out[1].startswith("refused " + gone + ": FileNotFoundError"), out[1])

    def test_only_the_first_files_are_opened(self):
        for i in range(6):
            self.make("f%d.txt" % i)
        paths = [os.path.join(self.root, "f%d.txt" % i) for i in range(6)]
        self.assertEqual(len(spike.try_read(paths)), 3)
        self.assertEqual(len(spike.try_read(paths, count=5)), 5)

    def test_describe_walk(self):
        w = {"folders": 41, "refused": 3, "files": 0, "sample": [], "deepest": 3, "stopped": False}
        self.assertEqual(spike.describe_walk(w), "41 folders opened (down to level 3), 3 refused, 0 files visible")
        w["stopped"] = True
        self.assertTrue(spike.describe_walk(w).endswith("(the walk was stopped by its limits)"))


if __name__ == "__main__":
    unittest.main()
