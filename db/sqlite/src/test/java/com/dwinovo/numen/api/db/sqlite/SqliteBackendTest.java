package com.dwinovo.numen.api.db.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SqliteBackendTest {

    /** 装进来的原生库在进程退出前一直被占着(Windows 上删不掉),所以解压目录放构建目录里,不放会被清理的临时目录。 */
    private static final Path NATIVE_DIR = Path.of("build", "sqlite-native-test").toAbsolutePath();

    @TempDir
    Path dir;

    @Test
    void opensWithOurSettingsWritesReadsAndSettles() throws Exception {
        Path file = dir.resolve("world.db");
        SqliteBackend backend = new SqliteBackend(file, NATIVE_DIR);
        try (Connection db = backend.open()) {
            assertEquals("wal", pragma(db, "journal_mode"));
            assertEquals("1", pragma(db, "synchronous"));
            assertEquals("5000", pragma(db, "busy_timeout"));
            assertEquals("1", pragma(db, "foreign_keys"));
            try (Statement s = db.createStatement()) {
                s.execute("CREATE TABLE note (id TEXT PRIMARY KEY, body TEXT NOT NULL)");
                s.execute("INSERT INTO note VALUES ('a', 'hello')");
                try (ResultSet rows = s.executeQuery("SELECT body FROM note WHERE id = 'a'")) {
                    assertTrue(rows.next());
                    assertEquals("hello", rows.getString(1));
                }
            }
            backend.settle(db);
            assertEquals(0, Files.size(Path.of(file + "-wal")), "the log is empty after settle");
            assertTrue(Files.size(file) > 0);
        }
        try (var extracted = Files.list(NATIVE_DIR)) {
            assertTrue(extracted.anyMatch(p -> p.getFileName().toString().startsWith("sqlite-")),
                    "the native library was extracted under the directory we gave");
        }
    }

    @Test
    void settleThrowsWhenCheckpointIsBusy() throws Exception {
        Path file = dir.resolve("busy.db");
        SqliteBackend backend = new SqliteBackend(file, NATIVE_DIR);
        try (Connection writer = backend.open();
             Connection reader = backend.open()) {
            try (Statement ws = writer.createStatement()) {
                ws.execute("PRAGMA busy_timeout = 50");
                ws.execute("CREATE TABLE note (id TEXT PRIMARY KEY, body TEXT NOT NULL)");
                ws.execute("INSERT INTO note VALUES ('a', 'first')");
            }
            reader.setAutoCommit(false);
            try (Statement rsStmt = reader.createStatement();
                 ResultSet rows = rsStmt.executeQuery("SELECT body FROM note")) {
                assertTrue(rows.next());
                try (Statement ws = writer.createStatement()) {
                    ws.execute("INSERT INTO note VALUES ('b', 'second')");
                }
                SQLException error = assertThrows(SQLException.class, () -> backend.settle(writer));
                assertTrue(error.getMessage().contains("WAL checkpoint incomplete"), error.getMessage());
            } finally {
                reader.rollback();
            }
            backend.settle(writer);
            assertEquals(0, Files.size(Path.of(file + "-wal")));
        }
    }

    private static String pragma(Connection db, String name) throws Exception {
        try (Statement s = db.createStatement(); ResultSet rows = s.executeQuery("PRAGMA " + name)) {
            rows.next();
            return rows.getString(1);
        }
    }

    @Test
    void snapshotIncludesCommittedWalDataAndDoesNotOverwriteTodaysBackup() throws Exception {
        var date = java.time.LocalDate.of(2026, 12, 26);
        Path file = dir.resolve("world's data.db");
        SqliteBackend backend = new SqliteBackend(file, NATIVE_DIR);
        backend.backupBeforeMigration(date);
        assertTrue(Files.notExists(file));
        Path copy = dir.resolve("backups/numen-auto-2026-12-26.db");
        try (Connection writer = backend.open(); Statement s = writer.createStatement()) {
            s.execute("CREATE TABLE state (body TEXT NOT NULL)");
            s.execute("INSERT INTO state VALUES ('first')");
            assertTrue(Files.size(Path.of(file + "-wal")) > 0);
            backend.backupBeforeMigration(date);
            s.execute("INSERT INTO state VALUES ('later')");
            backend.backupBeforeMigration(date);
            assertTrue(Files.size(copy) > 0);
        }
        try (Connection check = new SqliteBackend(copy, NATIVE_DIR).open();
             Statement stmt = check.createStatement(); ResultSet rows = stmt.executeQuery("SELECT body FROM state")) {
            assertTrue(rows.next());
            assertEquals("first", rows.getString(1));
            assertTrue(!rows.next());
        }
    }

    @Test
    void rotationLeavesManualFilesUntouched() throws Exception {
        Path file = dir.resolve("numen.db");
        SqliteBackend backend = new SqliteBackend(file, NATIVE_DIR);
        try (Connection writer = backend.open(); Statement s = writer.createStatement()) {
            s.execute("CREATE TABLE state (body TEXT NOT NULL)");
        }
        Path backups = Files.createDirectory(dir.resolve("backups"));
        Path manual = Files.writeString(backups.resolve("my-manual-copy.db"), "keep this");
        for (int day = 1; day <= 7; day++) {
            backend.backupBeforeMigration(java.time.LocalDate.of(2026, 12, day));
        }
        assertEquals("keep this", Files.readString(manual));
        try (var files = Files.list(backups)) {
            assertEquals(6, files.count());
        }
        assertTrue(Files.notExists(backups.resolve("numen-auto-2026-12-02.db")));
        assertTrue(Files.isRegularFile(backups.resolve("numen-auto-2026-12-03.db")));
    }

    @Test
    void failedSnapshotLeavesOriginalAndPreviousCopiesUntouched() throws Exception {
        Path file = Files.writeString(dir.resolve("numen.db"), "damaged database");
        Path backups = Files.createDirectory(dir.resolve("backups"));
        Path previous = Files.writeString(backups.resolve("numen-auto-2026-12-24.db"), "previous");
        SqliteBackend backend = new SqliteBackend(file, NATIVE_DIR);
        assertThrows(SQLException.class, () -> backend.backupBeforeMigration(java.time.LocalDate.of(2026, 12, 25)));
        assertEquals("damaged database", Files.readString(file));
        assertEquals("previous", Files.readString(previous));
        try (var files = Files.list(backups)) {
            assertEquals(1, files.count());
        }
    }

    @Test
    void gameSnapshotPairsOneDatabaseWithTheSameDaysWorldDataAndRotatesBoth() throws Exception {
        var date = java.time.LocalDate.of(2026, 12, 1);
        Path data = Files.createDirectories(dir.resolve("data"));
        Path projects = Files.writeString(data.resolve("numen_projects_sample.dat"), "original");
        Files.writeString(data.resolve("numen_places.dat"), "places");
        Files.writeString(data.resolve("other.dat"), "unrelated");
        var backend = new SqliteBackend(dir.resolve("numen.db"), NATIVE_DIR);
        try (var conn = backend.open(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE example (id INTEGER)");
        }
        backend.backupBeforeMigration(date, data);
        Files.writeString(projects, "later");
        backend.backupBeforeMigration(date, data);
        Path db = dir.resolve("backups/numen-auto-2026-12-01.db");
        var hash = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(db)));
        try (var zip = new java.util.zip.ZipFile(WorldSnapshot.sidecar(db).toFile())) {
            assertEquals(3, zip.size());
            assertEquals("original", new String(zip.getInputStream(
                    zip.getEntry("data/numen_projects_sample.dat")).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            var manifest = new String(zip.getInputStream(zip.getEntry("manifest.tsv")).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(manifest.contains(hash + "\t" + Files.size(db) + "\tnumen/numen.db"));
            assertTrue(manifest.contains("data/numen_places.dat"));
            assertTrue(!manifest.contains("other.dat"));
        }
        for (int i = 1; i <= 5; i++) backend.backupBeforeMigration(date.plusDays(i), data);
        assertTrue(Files.notExists(db));
        assertTrue(Files.notExists(WorldSnapshot.sidecar(db)));
        try (var backups = Files.list(dir.resolve("backups"))) {
            assertEquals(10, backups.count());
        }
    }

    @Test
    void changedWorldDataCannotBePublishedAsAnUnrelatedSnapshot() throws Exception {
        Path data = Files.createDirectories(dir.resolve("data"));
        Path item = Files.writeString(data.resolve("numen_example.dat"), "old");
        var original = WorldSnapshot.files(data);
        Files.writeString(item, "new");
        Path stage = Files.createTempFile(dir, "stage", ".zip");
        Path db = Files.writeString(dir.resolve("numen.db"), "db");
        assertThrows(java.io.IOException.class, () -> WorldSnapshot.pack(stage,
                java.time.LocalDate.of(2026, 12, 17), db, data, original));
        assertEquals("new", Files.readString(item));
        assertEquals("db", Files.readString(db));
    }

}
