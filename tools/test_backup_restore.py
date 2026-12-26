"""Run with python -B tools/test_backup_restore.py. All inputs are synthetic."""
from contextlib import closing
import gzip
from hashlib import sha256
from pathlib import Path
import runpy
import sqlite3
import tempfile
import unittest
import zipfile

run = runpy.run_path(str(Path(__file__).with_name("verify-and-stage-backup.py")))["run"]


class BackupRestore(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        self.db = self.home / "numen-auto-2026-12-26.db"
        self.out = self.home / "verified"
        with closing(sqlite3.connect(self.db)) as conn:
            conn.executescript("CREATE TABLE numen_schema(component TEXT, version INTEGER);"
                               "INSERT INTO numen_schema VALUES ('memory',1);"
                               "CREATE TABLE memory_entries(id INT);")
        self.archive = self.db.with_suffix(".world.zip")
        self.data = gzip.compress(b"\x0a\x00\x00\x0a\x00\x04data\x03\x00\x07version\x00\x00\x00\x01"
                                  b"\x09\x00\x08projects\x00\x00\x00\x00\x00\x09\x00\x05stock\x00\x00\x00\x00\x00\x00\x00")

    def bundle(self, day="2026-12-26", name="data/numen_projects_test.dat", raw=None, replace=None):
        raw = self.data if raw is None else raw
        db = self.db.read_bytes()
        report = (f"numen-world-v1\t{day}\n{sha256(db).hexdigest()}\t{len(db)}\tnumen/numen.db\n"
                  f"{sha256(raw).hexdigest()}\t{len(raw)}\t{name}\n")
        with zipfile.ZipFile(self.archive, "w") as archive:
            archive.writestr("manifest.tsv", report)
            archive.writestr(name, raw if replace is None else replace)

    def test_verify_only_then_stage_and_refuse_overwrite(self):
        self.bundle()
        self.assertEqual(run(self.db), ("2026-12-26", 1, 1, 1))
        self.assertFalse(self.out.exists())
        run(self.db, self.out)
        self.assertEqual((self.out / "numen/numen.db").read_bytes(), self.db.read_bytes())
        self.assertEqual((self.out / "data/numen_projects_test.dat").read_bytes(), self.data)
        with self.assertRaises(ValueError):
            run(self.db, self.out)

    def test_mismatches_and_corruption_never_create_output(self):
        for change in ({"day": "2026-12-25"}, {"name": "../unsafe.dat"}, {"raw": b"broken"},
                       {"raw": gzip.compress(b"\x0a\x00\x00\x0a\x00\x04data\x00\x00")}, {"replace": b"corrupt"}):
            with self.subTest(change=change):
                self.bundle(**change)
                with self.assertRaises(ValueError):
                    run(self.db, self.out)
                self.assertFalse(self.out.exists())
        self.bundle()
        self.db.write_bytes(self.db.read_bytes() + b"mismatch")
        with self.assertRaises(ValueError):
            run(self.db, self.out)

    def test_legacy_requires_explicit_selection_and_no_sqlite_sidecar(self):
        with self.assertRaises(ValueError):
            run(self.db, self.out)
        self.assertEqual(run(self.db, database_only=True)[2:], (0, 0))
        Path(str(self.db) + "-wal").write_bytes(b"orphan")
        with self.assertRaises(ValueError):
            run(self.db, self.out, True)
        self.assertFalse(self.out.exists())

    def test_order_and_project_files_are_staged_together(self):
        self.bundle()
        name = "data/numen_orders_test.dat"
        with zipfile.ZipFile(self.archive) as old:
            report = old.read("manifest.tsv").decode("utf-8")
        with zipfile.ZipFile(self.archive, "w") as bundle:
            bundle.writestr("manifest.tsv", report + f"{sha256(self.data).hexdigest()}\t{len(self.data)}\t{name}\n")
            bundle.writestr("data/numen_projects_test.dat", self.data)
            bundle.writestr(name, self.data)
        self.assertEqual(run(self.db, self.out)[2:], (2, 1))
        self.assertEqual((self.out / name).read_bytes(), self.data)

    def test_output_inside_an_existing_world_is_rejected(self):
        self.bundle()
        (self.home / "level.dat").write_bytes(b"test")
        with self.assertRaisesRegex(ValueError, "outside existing worlds"):
            run(self.db, self.out)
        self.assertFalse(self.out.exists())

    def test_valid_sqlite_with_orphaned_session_is_rejected(self):
        with closing(sqlite3.connect(self.db)) as conn:
            conn.executescript("INSERT INTO numen_schema VALUES ('stream',1);"
                               "CREATE TABLE stream_sessions(id TEXT, companion TEXT);"
                               "CREATE TABLE stream_current(session TEXT, companion TEXT);"
                               "CREATE TABLE stream_rows(session TEXT);"
                               "INSERT INTO stream_current VALUES ('lost','synthetic');")
        self.bundle()
        with self.assertRaisesRegex(ValueError, "orphaned session"):
            run(self.db, self.out)
        self.assertFalse(self.out.exists())


if __name__ == "__main__":
    unittest.main()
