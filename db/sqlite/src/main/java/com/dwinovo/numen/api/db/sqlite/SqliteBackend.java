package com.dwinovo.numen.api.db.sqlite;

import com.dwinovo.numen.api.db.Backend;

import org.sqlite.JDBC;
import org.sqlite.SQLiteJDBCLoader;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.LocalDate;
import java.util.Comparator;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

/**
 * 世界数据库的 SQLite 后端:打开一个库文件的连接,和把主文件收完整。
 *
 * <p>驱动是加载器嵌入的官方 org.xerial:sqlite-jdbc(NeoForge 的 jarJar、Fabric 的 include),原生库在它自己的 jar 里。
 * 别的模组也嵌了 sqlite-jdbc 时,加载器只留一份,原生库可能已经被那一份装好了,这时 {@code nativeDir} 用不上。
 */
public final class SqliteBackend implements Backend {

    /** 驱动自己读的系统属性:原生库解压到哪个目录。 */
    private static final String TMPDIR_PROPERTY = "org.sqlite.tmpdir";

    private static final Object LOCK = new Object();
    private static Driver driver;

    private final Path file;
    private final Path nativeDir;

    /**
     * @param file      库文件;不存在就新建,上级目录要已存在
     * @param nativeDir 原生库解压到的目录。整个 JVM 里原生库只装一次,以第一次打开时给的为准;驱动启动时会清掉这个目录里它自己上次留下的库,
     *                  所以要给本模组专用的目录,不要给共用的临时目录
     */
    public SqliteBackend(Path file, Path nativeDir) {
        this.file = file;
        this.nativeDir = nativeDir;
    }

    /** WAL 日志、同步档位 NORMAL(WAL 下进程被杀数据不坏)、忙等待五秒、外键开。 */
    @Override
    public Connection open() throws SQLException {
        Properties settings = new Properties();
        settings.setProperty("journal_mode", "WAL");
        settings.setProperty("synchronous", "NORMAL");
        settings.setProperty("busy_timeout", "5000");
        settings.setProperty("foreign_keys", "true");
        return driver(nativeDir).connect("jdbc:sqlite:" + file.toAbsolutePath(), settings);
    }

    /** 把 WAL 里的内容并回主文件并截断日志:返回后主文件自己就是完整的一份,可以直接拷走。 */
    @Override
    public void settle(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (!rs.next()) {
                throw new SQLException("PRAGMA wal_checkpoint(TRUNCATE) returned no row");
            }
            int busy = rs.getInt(1);
            int log = rs.getInt(2);
            int checkpointed = rs.getInt(3);
            if (busy != 0 || log != checkpointed) {
                throw new SQLException("WAL checkpoint incomplete (busy=" + busy
                        + ", log=" + log + ", checkpointed=" + checkpointed + ")");
            }
        }
    }

    private static Driver driver(Path nativeDir) throws SQLException {
        synchronized (LOCK) {
            if (driver == null) {
                driver = load(nativeDir);
            }
            return driver;
        }
    }

    private static Driver load(Path nativeDir) throws SQLException {
        String before = System.getProperty(TMPDIR_PROPERTY);
        boolean loaded;
        try {
            Files.createDirectories(nativeDir);
            // 驱动只认这个系统属性来决定原生库的解压目录,所以只在装原生库的这一下里设上,之后还原,不留在别人能读到的地方
            System.setProperty(TMPDIR_PROPERTY, nativeDir.toAbsolutePath().toString());
            loaded = SQLiteJDBCLoader.initialize();
        } catch (Exception e) {
            throw new SQLException("Cannot load the SQLite driver (native directory " + nativeDir + ")", e);
        } finally {
            if (before == null) {
                System.clearProperty(TMPDIR_PROPERTY);
            } else {
                System.setProperty(TMPDIR_PROPERTY, before);
            }
        }
        if (!loaded) {
            throw new SQLException("The SQLite native library was not loaded from " + nativeDir);
        }
        return new JDBC();
    }

    /**
     * 单机每天首次打开已有数据库时，在迁移前留一份快照，最多保留五天。
     * VACUUM INTO 读取一致的已提交数据，包括尚在 WAL 里的页。
     */
    public void backupBeforeMigration(LocalDate date) throws SQLException, IOException {
        backupBeforeMigration(date, null);
    }

    /** 游戏开服前传入同一世界的 data 目录。旧的单文件快照不与另一个时刻的数据配对。 */
    public void backupBeforeMigration(LocalDate date, Path worldData) throws SQLException, IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) == 0) return;
        Path directory = file.resolveSibling("backups");
        Files.createDirectories(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a local backup directory");
        }
        Path destination = directory.resolve("numen-auto-" + date + ".db");
        Path bundle = WorldSnapshot.sidecar(destination);
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) || Files.exists(bundle, LinkOption.NOFOLLOW_LINKS)) return;
        Path stage = Files.createTempFile(directory, ".snapshot-", ".tmp");
        Path archive = null;
        try {
            var originals = worldData == null ? null : WorldSnapshot.files(worldData);
            try (Connection source = open(); var copy = source.prepareStatement("VACUUM INTO ?")) {
                copy.setString(1, stage.toAbsolutePath().toString());
                copy.execute();
            }
            Properties readOnly = new Properties();
            readOnly.setProperty("open_mode", "1");
            try (Connection snapshot = driver(nativeDir).connect("jdbc:sqlite:" + stage.toAbsolutePath(), readOnly);
                 Statement stmt = snapshot.createStatement(); ResultSet rows = stmt.executeQuery("PRAGMA quick_check")) {
                if (!rows.next() || !"ok".equals(rows.getString(1)) || rows.next()) {
                    throw new SQLException("Snapshot failed SQLite quick_check");
                }
            }
            if (worldData != null) {
                archive = Files.createTempFile(directory, ".world-", ".tmp");
                WorldSnapshot.pack(archive, date, stage, worldData, originals);
            }
            Files.move(stage, destination);
            if (archive != null) Files.move(archive, bundle);
        } finally {
            Files.deleteIfExists(stage);
            if (archive != null) Files.deleteIfExists(archive);
        }
        try (var files = Files.list(directory)) {
            var old = files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> path.getFileName().toString().matches("numen-auto-\\d{4}-\\d{2}-\\d{2}\\.db"))
                    .filter(path -> path.getFileName().compareTo(destination.getFileName()) < 0)
                    .sorted(Comparator.reverseOrder()).skip(4).toList();
            for (Path path : old) {
                Files.deleteIfExists(path);
                Path sidecar = WorldSnapshot.sidecar(path);
                if (Files.isRegularFile(sidecar, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(sidecar);
            }
        }
    }
}
