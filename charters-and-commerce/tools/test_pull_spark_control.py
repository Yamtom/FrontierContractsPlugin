"""Збирач контролю на підробленому SFTP: сервер пише в базу, рве з’єднання або не має файлів."""

import contextlib
import io
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch

import pull_spark_control as pull


class FakeSftp:
    """Читає з локальної теки; hook викликається перед кожним завантаженням."""

    def __init__(self, root: Path, hook=lambda path: None):
        self.root, self.hook = root, hook

    def local(self, path: str) -> Path:
        return self.root / path.lstrip("/")

    def listdir_attr(self, path):
        return [types.SimpleNamespace(filename=f.name, st_mtime=int(f.stat().st_mtime), st_size=f.stat().st_size)
                for f in self.local(path).iterdir()]

    def get(self, remote, target):
        self.hook(remote)
        shutil.copyfile(self.local(remote), target)


class PullSparkControl(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        root = Path(temp.name)
        self.remote, self.out = root / "remote", root / "out"
        (self.remote / "plugins/spark").mkdir(parents=True)
        (self.remote / "plugins/ChartersAndCommerce").mkdir()
        self.out.mkdir()
        self.live = sqlite3.connect(self.remote / "plugins/ChartersAndCommerce/orders.db", isolation_level=None)
        self.addCleanup(self.live.close)
        self.live.execute("PRAGMA journal_mode=WAL")
        self.live.execute("CREATE TABLE jobs(id INTEGER PRIMARY KEY, note TEXT)")
        self.write(3)

    def write(self, rows):
        for _ in range(rows):
            self.live.execute("INSERT INTO jobs(note) VALUES(?)", ("x" * 900,))

    def rows(self):
        con = sqlite3.connect(f"{(self.out / 'live-db/orders.db').as_uri()}?mode=ro", uri=True)
        try:
            return con.execute("SELECT count(*) FROM jobs").fetchone()[0]
        finally:
            con.close()

    def pull(self, sftp=None):
        return pull.pull_db(sftp or FakeSftp(self.remote), self.out / "live-db", pause=0)

    def test_rows_that_are_only_in_the_wal_arrive_in_one_file(self):
        self.assertTrue((self.remote / "plugins/ChartersAndCommerce/orders.db-wal").stat().st_size)
        self.pull()
        self.assertEqual(3, self.rows())
        self.assertEqual(["orders.db"], [f.name for f in (self.out / "live-db").iterdir()])

    def test_a_checkpoint_between_the_two_files_is_noticed(self):
        calls = []

        def hook(path):
            calls.append(path)
            if len(calls) == 2:  # orders.db уже скопійовано, orders.db-wal ще ні
                self.live.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                self.write(2)
        self.pull(FakeSftp(self.remote, hook))
        self.assertEqual(5, self.rows())
        self.assertGreater(len(calls), 4)

    def test_a_failure_keeps_the_previous_copy(self):
        self.pull()

        def broken(path):
            raise OSError("з’єднання розірвано")
        with self.assertRaises(OSError):
            self.pull(FakeSftp(self.remote, broken))
        with self.assertRaisesRegex(pull.PullError, "змінювалася"):
            self.pull(FakeSftp(self.remote, lambda path: self.write(1)))
        self.assertEqual(3, self.rows())
        self.assertEqual(["live-db"], [f.name for f in self.out.iterdir()])

    def test_a_damaged_database_does_not_replace_a_good_copy(self):
        self.pull()
        self.live.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        self.live.close()
        db = self.remote / "plugins/ChartersAndCommerce/orders.db"
        data = bytearray(db.read_bytes())
        data[4096:4196] = b"\xff" * 100  # заголовок сторінки з рядками
        db.write_bytes(data)
        with self.assertRaisesRegex(pull.PullError, "пошкоджена"):
            self.pull()
        self.assertEqual(3, self.rows())

    def test_an_empty_database_does_not_replace_a_good_copy(self):
        self.pull()
        self.live.close()
        for name in ("orders.db", "orders.db-wal"):
            (self.remote / "plugins/ChartersAndCommerce" / name).write_bytes(b"")
        with self.assertRaisesRegex(pull.PullError, "жодної таблиці"):
            self.pull()
        self.assertEqual(3, self.rows())

    def test_a_copy_that_could_not_be_replaced_keeps_its_last_rows(self):
        folder = self.out / "live-db"
        folder.mkdir()
        for name in ("orders.db", "orders.db-wal", "orders.db-shm"):
            (folder / name).write_text("old " + name)
        replace = os.replace

        def busy(source, target):
            if Path(target) == folder / "orders.db":
                raise PermissionError("файл відкрила інша програма")
            replace(source, target)
        with patch.object(pull.os, "replace", busy), self.assertRaises(PermissionError):
            self.pull()
        self.assertEqual({n: "old " + n for n in ("orders.db", "orders.db-wal", "orders.db-shm")},
                         {f.name: f.read_text() for f in folder.iterdir()})
        self.assertEqual(["live-db"], [f.name for f in self.out.iterdir()])

    def test_relative_paths_survive_the_change_of_folder(self):
        server = self.out / "server"
        (server / "tools").mkdir(parents=True)
        (server / "backups/spark-baselines").mkdir(parents=True)
        (server / "tools/sync.py").write_text("SFTPSession = None\ndef load_config(): raise OSError('дійшло до з’єднання')\n", "utf-8")
        (self.out / "mine.sparkprofile").write_text("x")

        def command(*args):
            return subprocess.run([sys.executable, pull.__file__, *args], cwd=self.out, capture_output=True, text=True,
                                  encoding="utf-8")
        found = command("--server", "server", "--base", "mine.sparkprofile")
        self.assertIn("дійшло до з’єднання", found.stderr)
        missing = command("--server", "server")
        self.assertEqual(3, missing.returncode)
        self.assertIn("Немає базового профілю", missing.stderr)

    def test_the_parser_gets_full_paths_and_the_fresh_files(self):
        (self.remote / "plugins/spark/new.sparkprofile").write_text("new")
        server = self.out / "server"
        (server / "backups/spark-baselines").mkdir(parents=True)
        (self.out / "mine.sparkprofile").write_text("x")
        sync = types.SimpleNamespace(load_config=lambda: None,
                                     SFTPSession=lambda config: contextlib.nullcontext(FakeSftp(self.remote)))
        self.addCleanup(os.chdir, os.getcwd())
        self.addCleanup(sys.path.__setitem__, slice(None), sys.path[:])
        os.chdir(self.out)
        for ready, codes in ((0, [0, 1]), (2, [2])):
            os.chdir(self.out)
            calls, answers = [], iter(codes)
            argv = ["x", "--server", "server", "--base", "mine.sparkprofile", "--compare", "--write-report", "r.md"]
            with patch.dict(sys.modules, sync=sync), patch("sys.argv", argv), contextlib.redirect_stdout(io.StringIO()), \
                    patch.object(pull.subprocess, "call", lambda command: calls.append(command) or next(answers)):
                self.assertEqual(codes[-1], pull.main())
            self.assertEqual(len(codes), len(calls), "порівняння лише після готовності")
            folder = (server / "backups/spark-baselines").resolve()
            for path in ((self.out / "mine.sparkprofile").resolve(), folder / "new.sparkprofile",
                         folder / "live-db/orders.db", (self.out / "r.md").resolve()):
                self.assertTrue(all(str(path) in command for command in calls), path)

    def test_leftovers_of_an_older_copy_do_not_mix_in(self):
        folder = self.out / "live-db"
        folder.mkdir()
        for name in ("orders.db", "orders.db-wal", "orders.db-shm"):
            (folder / name).write_bytes(b"old")
        self.pull()
        self.assertEqual(3, self.rows())

    def test_newest_profile_is_chosen_by_time_not_by_name(self):
        spark = self.remote / "plugins/spark"
        for name, at in (("profile-2026-12-29.sparkprofile", 100), ("control.sparkprofile", 200), ("notes.txt", 300)):
            (spark / name).write_text(name)
            os.utime(spark / name, (at, at))
        sftp = FakeSftp(self.remote)
        with contextlib.redirect_stdout(io.StringIO()) as said:
            self.assertEqual("control.sparkprofile", pull.pull_profile(sftp, self.out).name)
        self.assertIn("--profile НАЗВА): profile-2026-12-29.sparkprofile", said.getvalue())
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual("profile-2026-12-29.sparkprofile",
                             pull.pull_profile(sftp, self.out, "profile-2026-12-29.sparkprofile").name)
        with self.assertRaisesRegex(pull.PullError, "control.sparkprofile"):
            pull.pull_profile(sftp, self.out, "missing.sparkprofile")

    def test_no_profile_and_a_torn_download(self):
        with self.assertRaises(pull.PullError):
            pull.pull_profile(FakeSftp(self.remote), self.out)
        (self.remote / "plugins/spark/a.sparkprofile").write_text("new")
        (self.out / "a.sparkprofile").write_text("old")

        def torn(path):
            (self.out / "a.sparkprofile.part").write_text("n")
            raise OSError("size mismatch")
        with self.assertRaises(OSError):
            pull.pull_profile(FakeSftp(self.remote, torn), self.out)
        self.assertEqual({"a.sparkprofile": "old"}, {f.name: f.read_text() for f in self.out.iterdir()})


if __name__ == "__main__":
    unittest.main()
