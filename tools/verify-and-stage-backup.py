#!/usr/bin/env python3
"""Verify a local Numen snapshot. Stage into a fresh directory only when --out is supplied."""
import argparse
from contextlib import closing
from datetime import date
import gzip
from hashlib import sha256
import io
import os
from pathlib import Path
import re
import sqlite3
import stat
import struct
import sys
import tempfile
import zipfile
import zlib

MIB = 1 << 20
DATA = re.compile(r"data/numen_[a-z0-9_-]{1,160}\.dat")
DB = "numen/numen.db"


def check(condition, message):
    if not condition:
        raise ValueError(message)


def copy_and_hash(src, dst, maximum):
    digest = sha256()
    size = 0
    with dst.open("xb") as target:
        while chunk := src.read(65536):
            size += len(chunk)
            check(size <= maximum, "file exceeds declared size")
            digest.update(chunk)
            target.write(chunk)
    return digest.hexdigest(), size


def verify_database(path):
    uri = path.resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        check(db.execute("PRAGMA quick_check").fetchmany(2) == [("ok",)], "SQLite quick_check failed")
        check(db.execute("PRAGMA foreign_key_check").fetchone() is None, "broken SQLite foreign key")
        tables = {row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table'")}
        check("numen_schema" in tables, "missing Numen schema")
        versions = dict(db.execute("SELECT component, version FROM numen_schema"))
        check(versions and all(type(v) is int and v > 0 for v in versions.values()), "invalid Numen schema versions")
        required = {"stream": {"stream_sessions", "stream_current", "stream_rows"},
                    "queue": {"queue_entries", "queue_counters"}, "memory": {"memory_entries"},
                    "roster": {"roster_entries", "roster_world"}, "timers": {"timer_entries"}, "people": {"people_seen"}}
        if versions.get("stream", 0) >= 3:
            required["stream"].add("stream_pictures")
        for component, names in required.items():
            if component in versions:
                check(names <= tables, "missing tables for " + component)
        if "stream" in versions:
            for table in ("stream_rows", "stream_current", "stream_pictures"):
                if table not in tables:
                    continue
                same = " AND t.companion=s.companion" if table == "stream_current" else ""
                query = ("SELECT 1 FROM " + table + " t LEFT JOIN stream_sessions s ON t.session=s.id" +
                         same + " WHERE s.id IS NULL LIMIT 1")
                check(db.execute(query).fetchone() is None, "orphaned session in " + table)
        if "queue" in versions:
            query = ("SELECT 1 FROM queue_entries e LEFT JOIN queue_counters c ON c.companion=e.companion "
                     "WHERE c.last_seq IS NULL OR e.seq>c.last_seq OR e.seq<=0 LIMIT 1")
            check(db.execute(query).fetchone() is None, "queue sequence mismatch")
        return len(versions)


def verify_nbt(path):
    # Java NBT string values use modified UTF-8. Keep names as bytes and skip opaque payloads.
    with path.open("rb") as raw:
        if raw.read(2) == b"\x1f\x8b":
            raw.seek(0)
            with gzip.GzipFile(fileobj=raw) as stream:
                buf = stream.read(64 * MIB + 1)
        else:
            raw.seek(0)
            buf = raw.read(64 * MIB + 1)
    check(len(buf) <= 64 * MIB, "uncompressed NBT exceeds limit")
    stream = io.BytesIO(buf)
    remaining = 2_000_000

    def take(n):
        check(0 <= n <= len(buf) - stream.tell(), "truncated NBT")
        return stream.read(n)

    def value(fmt):
        return struct.unpack(fmt, take(struct.calcsize(fmt)))[0]

    def text():
        return take(value(">H"))

    def payload(kind, depth, capture=False):
        nonlocal remaining
        remaining -= 1
        check(remaining >= 0 and depth < 96, "NBT nesting or count limit")
        if kind in (1, 2, 3, 4, 5, 6):
            take((0, 1, 2, 4, 8, 4, 8)[kind])
        elif kind in (7, 11, 12):
            take(value(">i") * {7: 1, 11: 4, 12: 8}[kind])
        elif kind == 8:
            text()
        elif kind == 9:
            item, count = value(">B"), value(">i")
            check(0 <= count <= remaining and item <= 12 and (not count or item), "invalid NBT list")
            for _ in range(count):
                payload(item, depth + 1)
        elif kind == 10:
            fields = {}
            while tag := value(">B"):
                name = text()
                if capture:
                    check(name not in fields and len(fields) < 4096, "invalid NBT fields")
                    fields[name] = tag
                child = payload(tag, depth + 1, depth == 0 and name == b"data")
                if depth == 0 and name == b"data":
                    check(tag == 10, "invalid world data compound")
                    if path.name.startswith("numen_projects_"):
                        check(child.get(b"version") == 3 and child.get(b"projects") == 9 and child.get(b"stock") == 9,
                              "incomplete Numen project or stock data")
            return fields
        else:
            raise ValueError("unknown NBT type")

    check(value(">B") == 10, "invalid NBT root")
    text()
    fields = payload(10, 0, True)
    check(fields.get(b"data") == 10 and stream.tell() == len(buf), "incomplete or trailing world data")


def unpack(archive, day, stage, db_info):
    with zipfile.ZipFile(archive, "r") as bundle:
        entries = bundle.infolist()
        check(len(entries) <= 2049 and len({e.filename for e in entries}) == len(entries), "invalid zip entry count")
        total = 0
        for info in entries:
            check(info.filename == info.orig_filename and
                  (DATA.fullmatch(info.filename) or info.filename == "manifest.tsv"), "unexpected zip path")
            check(info.file_size <= (MIB if info.filename == "manifest.tsv" else 64 * MIB), "large zip entry")
            check(not stat.S_ISLNK(info.external_attr >> 16), "links are not supported")
            total += info.file_size
        check(total <= 257 * MIB, "archive too large")
        check("manifest.tsv" in bundle.namelist(), "missing manifest")
        lines = bundle.read("manifest.tsv").decode("utf-8").splitlines()
        check(lines and lines[0] == "numen-world-v1\t" + day, "snapshot date or format mismatch")
        manifest = {}
        for line in lines[1:]:
            digest, length, name = line.split("\t")
            check(name not in manifest and re.fullmatch("[a-f0-9]{64}", digest) and length.isdecimal(),
                  "invalid snapshot manifest")
            manifest[name] = (digest, int(length))
        check(manifest.pop(DB, None) == db_info, "database does not match the world snapshot")
        check(set(manifest) == set(bundle.namelist()) - {"manifest.tsv"}, "payload differs from manifest")
        for name, expected in manifest.items():
            with bundle.open(name) as src:
                actual = copy_and_hash(src, stage / name, min(expected[1], 64 * MIB))
            check(actual == expected, "world data checksum mismatch")
            verify_nbt(stage / name)
        return len(manifest), sum(name.startswith("data/numen_projects_") for name in manifest)


def run(snapshot, out=None, database_only=False):
    snapshot = Path(snapshot)
    match = re.fullmatch(r"numen-auto-(\d{4}-\d{2}-\d{2})\.db", snapshot.name)
    check(match and snapshot.is_file() and not snapshot.is_symlink(), "expected a regular daily Numen snapshot")
    day = date.fromisoformat(match[1]).isoformat()
    archive = snapshot.with_suffix(".world.zip")
    check(not any(os.path.lexists(str(snapshot) + s) for s in ("-wal", "-shm", "-journal")), "unexpected SQLite sidecar")
    if database_only:
        check(not os.path.lexists(archive), "legacy mode is only for old database-only backups")
    else:
        check(archive.is_file() and not archive.is_symlink(), "missing matching .world.zip")
    if out is not None:
        out = Path(out).absolute()
        check(out.parent.is_dir() and not os.path.lexists(out), "output must be a new directory under an existing parent")
        check(not any((p / "level.dat").exists() for p in out.parent.resolve().parents)
              and not (out.parent / "level.dat").exists(), "choose an output directory outside existing worlds")
    with tempfile.TemporaryDirectory(prefix=".numen-check-", dir=out.parent if out else None) as scratch:
        stage = Path(scratch) / "verified"
        (stage / "numen").mkdir(parents=True)
        (stage / "data").mkdir()
        with snapshot.open("rb") as src:
            db_info = copy_and_hash(src, stage / DB, snapshot.stat().st_size)
        files, projects = (0, 0) if database_only else unpack(archive, day, stage, db_info)
        components = verify_database(stage / DB)
        if out is not None:
            check(not os.path.lexists(out), "output appeared during verification")
            stage.rename(out)
    return day, components, files, projects


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("snapshot", type=Path, help="numen-auto-YYYY-MM-DD.db next to its matching .world.zip")
    parser.add_argument("--out", type=Path, help="new and empty staging location outside your world")
    parser.add_argument("--database-only", action="store_true", help="allow a legacy snapshot without the world archive")
    args = parser.parse_args()
    try:
        day, components, files, projects = run(args.snapshot, args.out, args.database_only)
    except (ValueError, OSError, sqlite3.Error, zipfile.BadZipFile, zlib.error, EOFError, RuntimeError, NotImplementedError) as error:
        parser.exit(1, f"Verification failed ({type(error).__name__}). No restore was performed.\n" +
                    (str(error) + "\n" if isinstance(error, ValueError) else ""))
    print(f"Verified {day}, schema components={components}, world data files={files}, project/stock files={projects}.")
    if args.database_only:
        print("Legacy database only. No project or stock files are included.")
    if args.out:
        print("Staged in the new directory. No existing world was changed.")


if __name__ == "__main__":
    main()
