package com.dwinovo.numen.api.store;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 整个目录树的复制与删除:库里的目录型条目、旧数据的迁移、家的删除共用。 */
class TreesTest {

    private static void put(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void copyingBringsTheWholeTreeAndTheFirstLevelCanBeFiltered(@TempDir Path dir) throws IOException {
        put(dir.resolve("from/a.txt"), "a");
        put(dir.resolve("from/sub/b.txt"), "b");
        put(dir.resolve("from/skip/c.txt"), "c");

        Trees.copy(dir.resolve("from"), dir.resolve("all"));
        Trees.copy(dir.resolve("from"), dir.resolve("some"), name -> !name.equals("skip"));

        assertEquals("b", Files.readString(dir.resolve("all/sub/b.txt")));
        assertTrue(Files.exists(dir.resolve("all/skip/c.txt")));
        assertEquals("a", Files.readString(dir.resolve("some/a.txt")));
        assertFalse(Files.exists(dir.resolve("some/skip")));
    }

    @Test
    void deletingTakesTheTreeAndAMissingOneIsNothing(@TempDir Path dir) throws IOException {
        put(dir.resolve("t/a/b.txt"), "x");

        Trees.delete(dir.resolve("t"));
        Trees.delete(dir.resolve("t"));
        Trees.deleteFile(dir.resolve("t/a/b.txt"));

        assertFalse(Files.exists(dir.resolve("t")));
    }

    @Test
    void emptyParentsGoOneByOneUpToTheStopAndNoFurther(@TempDir Path dir) throws IOException {
        put(dir.resolve("root/skills/tlm/maid/references/a.md"), "a");
        put(dir.resolve("root/skills/numen/x/SKILL.md"), "x");
        Trees.deleteFile(dir.resolve("root/skills/tlm/maid/references/a.md"));

        Trees.deleteEmptyParents(dir.resolve("root/skills/tlm/maid/references"), dir.resolve("root"));

        assertFalse(Files.exists(dir.resolve("root/skills/tlm")), "空的一路清掉");
        assertTrue(Files.exists(dir.resolve("root/skills/numen/x/SKILL.md")), "不空的不动");
        assertTrue(Files.exists(dir.resolve("root")), "停点本身不删");
    }

    @Test
    void copyingARelativeFileTargetWithNoParentWorks(@TempDir Path dir) throws IOException {
        Path source = dir.resolve("src.txt");
        Files.writeString(source, "payload");
        Path relativeTarget = Path.of("trees-rel-copy-" + System.nanoTime() + ".tmp");
        try {
            Trees.copy(source, relativeTarget);
            assertEquals("payload", Files.readString(relativeTarget));
        } finally {
            Files.deleteIfExists(relativeTarget);
        }
    }

    @Test
    void copyingSkipsSymbolicLinksWithoutFollowingThem(@TempDir Path dir) throws IOException {
        put(dir.resolve("outside/secret.txt"), "secret");
        put(dir.resolve("from/normal.txt"), "ok");
        Path fileLink = dir.resolve("from/link.txt");
        Path dirLink = dir.resolve("from/linkdir");
        try {
            Files.createSymbolicLink(fileLink, dir.resolve("outside/secret.txt"));
            Files.createSymbolicLink(dirLink, dir.resolve("outside"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not permitted in this environment: " + e.getMessage());
        }

        Trees.copy(dir.resolve("from"), dir.resolve("to"));

        assertEquals("ok", Files.readString(dir.resolve("to/normal.txt")));
        assertFalse(Files.exists(dir.resolve("to/link.txt")));
        assertFalse(Files.exists(dir.resolve("to/linkdir")));
    }
}
