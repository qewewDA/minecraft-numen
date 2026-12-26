package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.agent.llm.Rows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class Token3ChatTest {
    @Test void requiresWorldAndRespectsClearAndTimestamps(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("chat.jsonl");
        String data = """
                {"role":"user","content":"old"}
                {"type":"clear"}
                {"role":"user","content":"hello","ts":112233}
                {
                {"role":"assistant","content":"hi","extras":{"reasoning_content":"private"}}
                {"role":"tool","content":"obsolete"}
                """;
        Files.writeString(file, data);
        assertTrue(Token3Chat.read(dir, "abc").isEmpty());
        Files.writeString(dir.resolve("world"), "abc");
        assertTrue(Token3Chat.read(dir, "other").isEmpty());
        var rows = Token3Chat.read(dir, "abc");
        assertEquals(2, Rows.lines(rows).size());
        assertEquals(112233L, Rows.timeOf(rows.get(0)));
        assertFalse(rows.toString().contains("private"));
        assertEquals(data, Files.readString(file));
    }

    @Test void summaryDoesNotRepeatTheRetainedTail(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("world"), "x");
        Files.writeString(dir.resolve("chat.jsonl"), """
                {"role":"user","content":"question"}
                {"type":"compact","content":"summary","preserved":[{"role":"user","content":"question"}]}
                """);
        var rows = Token3Chat.read(dir, "x");
        assertEquals(3, rows.size());
        assertNotNull(Rows.segmentOf(rows.get(1)));
        assertEquals(Rows.uuidOf(rows.get(0)), Rows.segmentOf(rows.get(1)).head());
    }

    @Test void repeatedCompactionCannotKeepAnObsoleteSummary(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("world"), "x");
        Files.writeString(dir.resolve("chat.jsonl"), """
                {"role":"user","content":"old"}
                {"type":"compact","content":"first"}
                {"role":"assistant","content":"recent"}
                {"type":"compact","content":"last","preserved":[{"role":"user","content":"gone"},{"role":"assistant","content":"recent"}]}
                """);
        var rows = Token3Chat.read(dir, "x");
        assertEquals(6, rows.size());
        assertEquals(Rows.uuidOf(rows.get(3)), Rows.segmentOf(rows.get(4)).head());
    }
}
