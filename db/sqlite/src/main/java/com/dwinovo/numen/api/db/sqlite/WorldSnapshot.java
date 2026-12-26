package com.dwinovo.numen.api.db.sqlite;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 服务器启动、世界加载之前取已保存的数据。摘要清单把同一次数据库快照与世界数据绑定。 */
final class WorldSnapshot {
    private static final long MAX_FILE = 64L << 20;
    private static final long MAX_TOTAL = 256L << 20;
    private static final int MAX_FILES = 2048;

    private WorldSnapshot() {}

    static Path sidecar(Path db) {
        return db.resolveSibling(db.getFileName().toString().replaceFirst("\\.db$", ".world.zip"));
    }

    record FileInfo(long size, String digest) {}

    static Map<String, FileInfo> files(Path directory) throws IOException {
        Map<String, FileInfo> result = new TreeMap<>();
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return result;
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid world data directory");
        long total = 0;
        try (var entries = Files.newDirectoryStream(directory, "numen_*.dat")) {
            for (Path path : entries) {
                String name = path.getFileName().toString();
                if (!name.matches("numen_[a-z0-9_-]{1,160}\\.dat") || result.size() >= MAX_FILES) {
                    throw new IOException("Unexpected world data file name or count");
                }
                FileInfo info = copy(path, OutputStream.nullOutputStream(), MAX_FILE);
                total += info.size();
                if (total > MAX_TOTAL) throw new IOException("World data snapshot too large");
                result.put(name, info);
            }
        }
        return result;
    }

    static void pack(Path archive, LocalDate date, Path database, Path directory,
                     Map<String, FileInfo> originals) throws IOException {
        var manifest = new StringBuilder("numen-world-v1\t").append(date).append('\n');
        add(manifest, "numen/numen.db", copy(database, OutputStream.nullOutputStream(), Long.MAX_VALUE));
        try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (var row : originals.entrySet()) {
                String name = "data/" + row.getKey();
                zip.putNextEntry(new ZipEntry(name));
                FileInfo saved = copy(directory.resolve(row.getKey()), zip, MAX_FILE);
                zip.closeEntry();
                if (!row.getValue().equals(saved)) throw new IOException("World data changed during snapshot");
                add(manifest, name, saved);
            }
            if (!files(directory).equals(originals)) throw new IOException("World data set changed during snapshot");
            zip.putNextEntry(new ZipEntry("manifest.tsv"));
            zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private static void add(StringBuilder text, String path, FileInfo info) {
        text.append(info.digest()).append('\t').append(info.size()).append('\t').append(path).append('\n');
    }

    private static FileInfo copy(Path source, OutputStream out, long limit) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || Files.size(source) > limit) {
            throw new IOException("Expected a bounded regular snapshot file");
        }
        try (var in = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            var hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            long size = 0;
            for (int n; (n = in.read(buffer)) != -1; ) {
                size += n;
                if (size > limit) throw new IOException("World data grew during snapshot");
                hash.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            return new FileInfo(size, HexFormat.of().formatHex(hash.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
