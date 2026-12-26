# EVLC: add-on engine. Tests of the SQLite jail of evlc_kodi.runner: an add-on may open the databases of its own profile (read and write) and the
# files of the add-ons that it needs (read-only), nothing else. Run with Python 3.11 and 3.13:
#   python3.13 -I application/engine-app/src/test/python/test_sqlite_jail.py
import os
import shutil
import sqlite3
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.abspath(os.path.join(HERE, "..", "..", "main", "python")))

from evlc_kodi import runner  # noqa: E402

# the PRAGMAs that Otaku runs on every database it opens (resources/lib/ui/database.py, class SQL)
OTAKU_SEQUENCE = ("PRAGMA foreign_keys = ON", "PRAGMA synchronous = OFF", "PRAGMA journal_mode = WAL", "PRAGMA mmap_size = 268435456")


class Ctx:
    """The part of core.Context that the jail uses."""

    def __init__(self, addons):
        self.addons = addons
        self.roots = {}
        self.aborted = False
        self.logs = []

    def log(self, level, text):
        self.logs.append((level, text))


def make_db(path, wal):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    con = sqlite3.connect(path)
    con.execute("PRAGMA journal_mode=%s" % ("WAL" if wal else "DELETE"))
    con.execute("CREATE TABLE info (api_name TEXT PRIMARY KEY, client_id TEXT)")
    con.execute("INSERT INTO info VALUES ('Simkl', 'id-1')")
    con.commit()
    con.close()
    for suffix in ("-wal", "-shm"):
        if os.path.exists(path + suffix):
            os.remove(path + suffix)


def otaku_get_info(path, name="Simkl"):
    """What Otaku does (SQL context manager and database.get_info), with the connect of sqlite3 as the jail has put it."""
    from sqlite3 import dbapi2
    con = dbapi2.connect(path, timeout=30, isolation_level=None)
    try:
        for pragma in OTAKU_SEQUENCE:
            con.execute(pragma)
        row = con.execute("SELECT api_name, client_id FROM info WHERE api_name=?", (name,)).fetchone()
        return row
    finally:
        con.close()


class JailTest(unittest.TestCase):
    def setUp(self):
        self.base = tempfile.mkdtemp(prefix="evlc_jail_")
        self.addCleanup(shutil.rmtree, self.base, True)
        self.addons = os.path.join(self.base, "addons")
        self.profile = os.path.join(self.base, "userdata", "plugin.video.demo")
        os.makedirs(self.profile)
        self.main_path = os.path.join(self.addons, "plugin.video.demo")
        os.makedirs(self.main_path)
        self.ctx = Ctx({"plugin.video.demo": {"path": self.main_path, "profile": self.profile}})
        self.main = {"path": self.main_path, "profile": self.profile}

    def jail(self, extra_addon_dirs=()):
        for d in extra_addon_dirs:
            self.ctx.addons[os.path.basename(d)] = {"path": d}
        runner._install_sqlite_jail(self.main, self.ctx)
        self.addCleanup(runner._uninstall_sqlite_jail)

    def logs(self):
        return [text for _, text in self.ctx.logs]

    def test_addon_database_in_wal_mode(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=True)
        self.jail([ctx_dir])
        self.assertEqual(otaku_get_info(db), ("Simkl", "id-1"))
        # nothing is written next to the file of an add-on
        self.assertEqual(sorted(os.listdir(ctx_dir)), ["info.db"])

    def test_addon_database_not_in_wal_mode_with_the_otaku_pragmas(self):
        # this ended the add-on with "attempt to write a readonly database" when the file was opened with mode=ro only
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        self.assertEqual(otaku_get_info(db), ("Simkl", "id-1"))
        self.assertEqual(sorted(os.listdir(ctx_dir)), ["info.db"])

    def test_addon_database_in_a_folder_that_cannot_be_written(self):
        if os.geteuid() == 0:
            self.skipTest("root can write to any folder")
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=True)
        os.chmod(ctx_dir, 0o555)
        self.addCleanup(os.chmod, ctx_dir, 0o755)
        self.jail([ctx_dir])
        self.assertEqual(otaku_get_info(db), ("Simkl", "id-1"))

    def test_addon_database_cannot_be_written(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        con = sqlite3.connect(db)
        with self.assertRaises(sqlite3.OperationalError):
            con.execute("INSERT INTO info VALUES ('Other', 'id-2')")
        con.close()

    def test_a_uri_with_another_mode_for_an_addon_database_is_still_read_only(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        con = sqlite3.connect("file:" + db + "?mode=rwc", uri=True)
        with self.assertRaises(sqlite3.OperationalError):
            con.execute("INSERT INTO info VALUES ('Other', 'id-2')")
        con.close()

    def test_folder_name_with_characters_of_a_uri(self):
        ctx_dir = os.path.join(self.addons, "context demo #1?%41")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        self.assertEqual(otaku_get_info(db), ("Simkl", "id-1"))

    def test_read_only_pragmas_are_skipped_and_reading_pragmas_work(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        con = sqlite3.connect(db)
        self.assertEqual(con.execute("PRAGMA journal_mode = WAL").fetchall(), [])
        self.assertEqual(con.execute("PRAGMA user_version = 7").fetchall(), [])
        self.assertEqual(con.execute("PRAGMA user_version").fetchall(), [(0,)])
        self.assertEqual([r[1] for r in con.execute("PRAGMA table_info(info)")], ["api_name", "client_id"])
        con.close()

    def test_profile_database_can_be_read_and_written(self):
        self.jail()
        db = os.path.join(self.profile, "cache.db")
        con = sqlite3.connect(db, isolation_level=None)
        self.assertEqual(con.execute("PRAGMA journal_mode = WAL").fetchone(), ("wal",))
        con.execute("CREATE TABLE t (k TEXT PRIMARY KEY, v TEXT)")
        con.execute("INSERT INTO t VALUES ('a', 'b')")
        reader = sqlite3.connect(db)
        self.assertEqual(reader.execute("SELECT v FROM t WHERE k='a'").fetchone(), ("b",))
        reader.close()
        con.close()

    def test_databases_elsewhere_are_refused(self):
        elsewhere = os.path.join(self.base, "other", "x.db")
        make_db(elsewhere, wal=False)   # made before the jail is up: the jail would refuse the test itself
        self.jail()
        with self.assertRaises(PermissionError):
            sqlite3.connect(elsewhere)
        with self.assertRaises(PermissionError):
            sqlite3.connect("info.db")   # a relative name: the folder it means is the working folder of the engine
        with self.assertRaises(PermissionError):
            sqlite3.connect("file:" + elsewhere + "?mode=ro", uri=True)
        self.assertTrue(any("outside sandbox" in t for t in self.logs()))

    def test_memory_databases_are_allowed(self):
        self.jail()
        con = sqlite3.connect(":memory:")
        con.execute("CREATE TABLE t (x)")
        con.close()

    def test_attach_and_load_extension_are_refused(self):
        self.jail()
        con = sqlite3.connect(":memory:")
        with self.assertRaises(sqlite3.DatabaseError):
            con.execute("ATTACH DATABASE ':memory:' AS other")
        with self.assertRaises(sqlite3.DatabaseError):
            con.execute("SELECT load_extension('x')")
        con.close()

    def test_each_database_is_named_once_in_the_log(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        db = os.path.join(ctx_dir, "info.db")
        make_db(db, wal=False)
        self.jail([ctx_dir])
        for _ in range(3):
            otaku_get_info(db)
        named = [t for t in self.logs() if "info.db" in t]
        self.assertEqual(len(named), 1, named)
        self.assertIn("read-only", named[0])

    def test_a_missing_file_of_an_addon_is_named(self):
        ctx_dir = os.path.join(self.addons, "context.demo")
        os.makedirs(ctx_dir)
        self.jail([ctx_dir])
        with self.assertRaises(sqlite3.OperationalError):
            sqlite3.connect(os.path.join(ctx_dir, "info.db"))
        self.assertTrue(any("no database file" in t for t in self.logs()), self.logs())

    def test_uninstall_gives_back_the_original_connect(self):
        self.jail()
        runner._uninstall_sqlite_jail()
        self.assertIs(sqlite3.connect, runner._ORIG_SQLITE_CONNECT)
        self.assertIs(sqlite3.dbapi2.connect, runner._ORIG_DBAPI2_CONNECT)


if __name__ == "__main__":
    unittest.main()
