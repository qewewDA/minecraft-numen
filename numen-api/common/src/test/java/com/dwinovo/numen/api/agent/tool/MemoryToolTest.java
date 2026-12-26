package com.dwinovo.numen.api.agent.tool;

import com.dwinovo.numen.api.agent.memory.NoteBook;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 札记工具,从模型的入口调:记一条、读回它的正文、忘掉它;记下的那一行照旧出现在注入的 {@code <memory>} 里。札记放在内存里的假服务端上。
 */
class MemoryToolTest {

    private static final UUID HER = UUID.randomUUID();

    private static NoteBook notes;

    @BeforeAll
    static void books() {
        notes = new NoteBook(new com.dwinovo.numen.api.agent.memory.MemoryShelf(), () -> 7);
    }

    /** 她的札记在手的锚点;技能这里用不上。 */
    private static com.dwinovo.numen.api.agent.tool.ToolAnchor anchor() {
        return new com.dwinovo.numen.api.agent.tool.ToolAnchor() {
            @Override
            public UUID entityUuid() {
                return HER;
            }

            @Override
            public NoteBook notes() {
                return notes;
            }

            @Override
            public com.dwinovo.numen.api.agent.skill.SkillRegistry skills() {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<String> searchApi(String query, int maxResults) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<com.dwinovo.numen.api.contact.Reply> listContacts() {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<com.dwinovo.numen.api.contact.Reply> readMessages(String contact, Long before, int limit) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<com.dwinovo.numen.api.contact.Reply> sendMessage(String to, String message, boolean everyone) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<com.dwinovo.numen.api.scene.SceneReply> scene(
                    com.dwinovo.numen.api.scene.SceneRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public java.util.concurrent.CompletableFuture<com.dwinovo.numen.api.agent.llm.KeptPicture> keepPicture(
                    com.dwinovo.numen.api.agent.provider.Picture picture) {
                throw new UnsupportedOperationException();
            }

            @Override
            public QuestionDesk questions() {
                throw new UnsupportedOperationException();
            }

            @Override
            public boolean channelVisit() {
                return false;
            }
        };
    }

    /** 调一次:参数是那段 JSON 文本,交回这次调用的结果。 */
    private static JsonObject call(String args) {
        AtomicReference<String> result = new AtomicReference<>();
        new MemoryTool().invoke(new ToolCall("m1", MemoryTool.NAME, args, anchor(), result::set));
        return JsonParser.parseString(result.get()).getAsJsonObject();
    }

    @Test
    void aNoteIsRememberedRecalledAndForgotten() {
        JsonObject wrote = call("{\"command\": \"remember\", \"name\": \"main-base\", \"description\": "
                + "\"main base -340,68,120\", \"content\": \"door faces east\"}");
        assertTrue(wrote.get("success").getAsBoolean(), wrote.toString());
        assertTrue(notes.formatXml().contains("main base -340,68,120"),
                "the description is the line in <memory>: " + notes.formatXml());

        JsonObject read = call("{\"command\": \"recall\", \"name\": \"main-base\"}");
        assertTrue(read.get("message").getAsString().contains("door faces east"), read.toString());

        assertTrue(call("{\"command\": \"forget\", \"name\": \"main-base\"}").get("success").getAsBoolean());
        assertNull(notes.find("main-base"));
        JsonObject gone = call("{\"command\": \"recall\", \"name\": \"main-base\"}");
        assertFalse(gone.get("success").getAsBoolean());
        assertTrue(gone.get("message").getAsString().startsWith("no note named main-base"), gone.toString());
    }

    /** 外部连进来的大脑没有每轮注入的索引:recall 不点名就交回索引。 */
    @Test
    void recallWithNoNameReturnsTheIndex() {
        assertEquals("(you have no notes)", call("{\"command\": \"recall\"}").get("message").getAsString());
        call("{\"command\": \"remember\", \"name\": \"main-base\", \"description\": \"main base -340,68,120\"}");

        String index = call("{\"command\": \"recall\"}").get("message").getAsString();

        assertTrue(index.startsWith("<memory") && index.contains("main base -340,68,120"), index);
    }

    @Test
    void filteredRecallFindsProjectsAndHabitsWithoutReturningBodiesOrChangingNotes() {
        try {
            for (String type : java.util.List.of("project", "habit", "event")) {
                assertTrue(call("""
                        {"command":"remember","name":"spring-%s","type":"%s","description":"河畔工坊","content":"private detail"}
                        """.formatted(type, type)).get("success").getAsBoolean());
            }
            int before = notes.revision();
            String found = call("""
                    {"command":"recall","type":"project","query":"工坊"}
                    """).get("message").getAsString();
            assertTrue(found.contains("spring-project"));
            assertFalse(found.contains("spring-habit"));
            assertFalse(found.contains("private detail"));
            assertTrue(call("""
                    {"command":"recall","query":"SPRING-HABIT"}
                    """).get("message").getAsString().contains("spring-habit"));
            assertFalse(call("""
                    {"command":"recall","type":"unknown"}
                    """).get("success").getAsBoolean());
            assertEquals(before, notes.revision());
        } finally {
            for (String type : java.util.List.of("project", "habit", "event")) notes.forget("spring-" + type);
        }
    }

    /** 写入未知种类时当场拒绝，什么都不落盘。 */
    @Test
    void aNoteOfAnUnknownTypeIsRefused() {
        JsonObject wrote = call("{\"command\": \"remember\", \"name\": \"chores\", \"description\": \"sweep\", "
                + "\"type\": \"todo\"}");
        assertFalse(wrote.get("success").getAsBoolean());
        assertTrue(wrote.get("message").getAsString().contains("owner, world, lesson"), wrote.toString());
        assertNull(notes.find("chores"));
    }

    @Test
    void sharedHistoryFollowsCorrectionsAndForgettingWithoutReadingBodies() {
        try {
            call("{\"command\":\"remember\",\"name\":\"gate\",\"type\":\"project\",\"description\":\"East Gate built\",\"content\":\"private details\"}");
            call("{\"command\":\"remember\",\"name\":\"walk\",\"type\":\"event\",\"description\":\"east gate visit\"}");
            var reply = call("{\"command\":\"timeline\",\"query\":\"EAST GATE\"}");
            assertTrue(reply.get("success").getAsBoolean(), reply.toString());
            var line = reply.get("message").getAsString();
            assertTrue(line.contains("milestone days: 1") && line.contains("Matching notes: 2"), line);
            assertFalse(line.contains("private details"));
            call("{\"command\":\"remember\",\"name\":\"gate\",\"type\":\"project\",\"description\":\"West Gate built\"}");
            assertFalse(MemoryTool.timeline(notes, "East Gate").contains("built"));
            notes.forget("walk");
            assertEquals("(no matching shared history)", MemoryTool.timeline(notes, "east gate"));
        } finally {
            notes.forget("walk");
            notes.forget("gate");
        }
    }

    @Test
    void sharedHistoryGrowsWithSeparateDaysAndShrinksAfterCorrections() {
        var day = new java.util.concurrent.atomic.AtomicInteger(3);
        var own = new NoteBook(new com.dwinovo.numen.api.agent.memory.MemoryShelf(), day::get);
        own.write("owner", "东门只看完成汇报", "owner", "");
        own.write("where", "东门位置", "world", "");
        assertTrue(MemoryTool.timeline(own, "东门").contains("no shared milestones recorded"));
        own.write("gate", "东门选址", "project", "");
        own.write("gather", "东门备料", "event", "");
        assertTrue(MemoryTool.timeline(own, "东门").contains("one day of shared milestones"));
        day.incrementAndGet();
        own.write("done", "东门完工", "event", "");
        assertTrue(MemoryTool.timeline(own, "东门").contains("repeated collaboration"));
        own.forget("done");
        assertTrue(MemoryTool.timeline(own, "东门").contains("milestone days: 1"));
        own.clear();
        assertEquals("(no matching shared history)", MemoryTool.timeline(own, null));
    }

    @Test
    void onlyEightRecentEntriesAppearAndOnlyEventAndProjectDaysCount() {
        var own = new NoteBook(new com.dwinovo.numen.api.agent.memory.MemoryShelf(), () -> 7);
        var headers = new java.util.ArrayList<NoteBook.Header>();
        for (int i = 0; i < 12; i++) {
            headers.add(new NoteBook.Header("marker-" + i, "note " + i, i < 4 ? "habit" : "event", i));
        }
        own.load(headers);
        String summary = MemoryTool.timeline(own, null);
        assertTrue(summary.contains("days: 8") && summary.contains("Matching notes: 12"), summary);
        assertEquals(9, summary.lines().count());
        assertTrue(summary.contains("longer shared history"));
        assertTrue(summary.contains("marker-11"));
        assertFalse(summary.contains("marker-3"));
    }
}
