package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.provider.AnthropicProvider;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 对话记录的行:写成 Claude Code 会话记录的样子,读回来是同一段上下文;面板与模型各读各的视图。 */
class RowsTest {

    private static final ConvoState.Msg USER = new ConvoState.Msg.User("<query>去挖点铁</query>");
    private static final ConvoState.Msg CALL = new ConvoState.Msg.Assistant(new AssistantTurn("好的",
            List.of(new LlmToolCall("c1", "goto", "{\"x\":1}"), new LlmToolCall("c2", "dig", "{}")), null));
    private static final ConvoState.Msg RESULT = new ConvoState.Msg.Tool("c1", "{\"success\":true}");
    private static final ConvoState.Msg REPLY = new ConvoState.Msg.Assistant(new AssistantTurn("挖完了", List.of(), null));

    /** 把消息按顺序写成行(一条消息可能是好几行)。 */
    private static List<JsonObject> write(Rows.Writer writer, ConvoState.Msg... messages) {
        List<JsonObject> rows = new ArrayList<>();
        for (ConvoState.Msg msg : messages) {
            rows.addAll(writer.write(msg));
        }
        return rows;
    }

    /** 和服务端打开会话时问的是同样几件事(最后一条边界、它指着的保留段、最后一次设定目标起的状态行),只是在一张表上问。 */
    static Rows.Opening open(List<JsonObject> all) {
        int boundary = -1;
        int set = -1;
        for (int i = 0; i < all.size(); i++) {
            String mark = Rows.markOf(all.get(i));
            if (Rows.MARK_BOUNDARY.equals(mark)) {
                boundary = i;
            } else if (Rows.MARK_GOAL_SET.equals(mark)) {
                set = i;
            }
        }
        List<JsonObject> preserved = List.of();
        Rows.Segment segment = boundary < 0 ? null : Rows.segmentOf(all.get(boundary));
        if (segment != null) {
            List<JsonObject> found = Rows.preserved(all.subList(0, boundary), segment);
            preserved = found == null ? List.of() : found;
        }
        List<JsonObject> later = new ArrayList<>();
        for (int i = set + 1; set >= 0 && i < all.size(); i++) {
            if (Rows.MARK_GOAL.equals(Rows.markOf(all.get(i)))) {
                later.add(all.get(i));
            }
        }
        List<JsonObject> tail = boundary < 0 ? all : all.subList(boundary, all.size());
        return Rows.opening(tail, boundary >= 0, preserved, Rows.goalRows(set < 0 ? null : all.get(set), later));
    }

    private static List<ConvoState.Msg> context(List<JsonObject> rows) {
        Rows.Opening opening = open(rows);
        return Rows.replay(opening.rows(), opening.last()).context();
    }

    private static List<ConvoState.Msg> shown(List<JsonObject> rows) {
        return Rows.lines(rows).stream().map(Rows.Line::msg).toList();
    }

    @Test
    void theRecordIsClaudeCodesTranscriptAndReadsBackAsTheSameContext() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = write(writer, USER, CALL, RESULT, REPLY);

        assertEquals(List.of(USER, CALL, RESULT, REPLY), context(rows));
        assertEquals(List.of("user", "assistant", "assistant", "assistant", "user", "assistant"),
                rows.stream().map(r -> r.get("type").getAsString()).toList(), "one row per assistant block");
        assertEquals("text", rows.get(1).getAsJsonObject("message").getAsJsonArray("content").get(0)
                .getAsJsonObject().get("type").getAsString());
        assertEquals("tool_use", rows.get(2).getAsJsonObject("message").getAsJsonArray("content").get(0)
                .getAsJsonObject().get("type").getAsString());
        assertEquals(rows.get(1).getAsJsonObject("message").get("id"), rows.get(2).getAsJsonObject("message").get("id"),
                "the blocks of one reply share message.id");
        assertEquals(rows.get(0).get("uuid"), rows.get(1).get("parentUuid"), "rows form a chain");
    }

    @Test
    void aToolResultPointsAtTheRowThatCalledIt() {
        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, CALL, RESULT);

        assertEquals("c1", rows.get(4).getAsJsonObject("message").getAsJsonArray("content").get(0).getAsJsonObject()
                .get("tool_use_id").getAsString());
        assertEquals(rows.get(2).get("uuid").getAsString(), rows.get(4).get("sourceToolAssistantUUID").getAsString());
    }

    @Test
    void thinkingTheSignatureAndTheOriginSurviveTheRoundTrip() {
        JsonObject extras = new JsonObject();
        extras.addProperty(AnthropicProvider.SIGNATURE_KEY, "sig-1");
        extras.addProperty("other", "kept");
        ConvoState.Msg thought = new ConvoState.Msg.Assistant(new AssistantTurn("先去矿洞", List.of(), extras,
                "背包里没镐", "anthropic/vendor/some/model"));
        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, thought);

        assertEquals(List.of(USER, thought), context(rows));
        JsonObject block = rows.get(1).getAsJsonObject("message").getAsJsonArray("content").get(0).getAsJsonObject();
        assertEquals("thinking", block.get("type").getAsString());
        assertEquals("sig-1", block.get("signature").getAsString(), "the signature is the thinking block's own");
        assertEquals("some/model", rows.get(1).getAsJsonObject("message").get("model").getAsString());
    }

    @Test
    void theNonStandardFieldsOfAToolCallSurviveTheRoundTrip() {
        JsonObject extras = new JsonObject();
        extras.addProperty("extra_content", "sig");
        ConvoState.Msg call = new ConvoState.Msg.Assistant(new AssistantTurn("",
                List.of(new LlmToolCall("c1", "goto", "{}", extras), new LlmToolCall("c2", "dig", "{}")), null));

        assertEquals(List.of(USER, call), context(write(new Rows.Writer("1.0"), USER, call)));
    }

    @Test
    void anOwnerStopIsTheInterruptedRowAndAnyOtherCutIsAnApiErrorRowWithItsStructuredCause() {
        ConvoState.Msg stop = new ConvoState.Msg.Halt(Rows.OWNER_STOP_WORDS, Rows.OWNER_STOP_CODE, List.of());
        ConvoState.Msg failed = new ConvoState.Msg.Halt("this turn did not reach the model", "llm.unauthorized",
                List.of("401", "api.example.com"));
        ConvoState.Msg plain = new ConvoState.Msg.Halt("old cut");
        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, stop, failed, plain);

        assertEquals(Rows.INTERRUPTED, rows.get(1).getAsJsonObject("message").get("content").getAsString());
        assertTrue(rows.get(2).get("isApiErrorMessage").getAsBoolean());
        assertEquals("llm.unauthorized", rows.get(2).get("code").getAsString());
        assertEquals(List.of(USER, stop, failed, plain), context(rows));
        assertEquals(List.of(USER, stop, failed, plain), shown(rows), "the panel draws the cuts as they were");
    }

    @Test
    void metaTextIsReadByTheModelButNotDrawnByThePanel() {
        ConvoState.Msg meta = new ConvoState.Msg.User("Stop hook feedback:\n[c]: more", true);
        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, meta, REPLY);

        assertEquals(List.of(USER, meta, REPLY), context(rows));
        assertEquals(List.of(USER, REPLY), shown(rows));
        assertTrue(rows.get(1).get("isMeta").getAsBoolean());
    }

    @Test
    void aCompactionKeepsTheTailVerbatimAndOpeningReplaysSummaryTailThenWhatCameAfter() {
        Rows.Writer writer = new Rows.Writer("1.0");
        ConvoState.Msg old = new ConvoState.Msg.User("<query>很久以前</query>");
        ConvoState.Msg oldReply = new ConvoState.Msg.Assistant(new AssistantTurn("嗯", List.of(), null));
        List<JsonObject> rows = write(writer, old, oldReply, USER, REPLY);
        rows.addAll(writer.compact("[摘要]", 2, new JsonObject()));
        ConvoState.Msg later = new ConvoState.Msg.User("<query>后来</query>");
        rows.addAll(writer.write(later));

        Rows.Opening opening = open(rows);

        assertEquals(List.of(new ConvoState.Msg.User("[摘要]"), USER, REPLY, later),
                Rows.replay(opening.rows(), opening.last()).context(), "summary, the kept tail, then the new rows");
        assertEquals(rows.get(rows.size() - 1).get("uuid").getAsString(), opening.last());
        assertEquals(List.of(old, oldReply, USER, REPLY, new ConvoState.Msg.User(Rows.COMPACT_DIVIDER), later),
                shown(rows), "the panel sees every row once, the compaction as a divider");
        JsonObject boundary = rows.get(4);
        assertEquals("compact_boundary", boundary.get("subtype").getAsString());
        assertTrue(boundary.get("parentUuid").isJsonNull());
        assertEquals(rows.get(3).get("uuid"), boundary.get("logicalParentUuid"));
    }

    @Test
    void aWriterThatAdoptsAReplayContinuesTheChainAndKnowsWhatItCanKeep() {
        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, CALL, RESULT);
        Rows.Opening opening = open(rows);

        Rows.Writer second = new Rows.Writer("1.0");
        second.adopt(Rows.replay(opening.rows(), opening.last()));
        List<JsonObject> more = second.write(REPLY);

        assertEquals(rows.get(rows.size() - 1).get("uuid"), more.get(0).get("parentUuid"));
        List<JsonObject> boundary = second.compact("[摘要]", 1, null);
        assertEquals(more.get(0).get("uuid"), boundary.get(0).getAsJsonObject("compactMetadata")
                .getAsJsonObject("preservedSegment").get("headUuid"));
    }

    @Test
    void stateRowsAreNotInTheContextAndTheLatestGoalIsTheOneStillAlive() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = write(writer, USER);
        rows.add(writer.attach(Rows.GOAL_STATUS, goal("挖铁", false, null, true)));
        rows.add(writer.attach(Rows.GOAL_STATUS, goal("挖铁", false, "还差 30 个", false)));
        rows.add(writer.attach(Rows.PERSONA_CHANGED, new JsonObject()));

        Rows.Opening opening = open(rows);
        Rows.Goal goal = Rows.goal(opening.goal());

        assertEquals(List.of(USER), Rows.replay(opening.rows(), opening.last()).context());
        assertEquals("挖铁", goal.condition());
        assertEquals(2, goal.rounds());
        assertEquals("还差 30 个", goal.reason());
        assertEquals(new ConvoState.Msg.User(Rows.PERSONA_DIVIDER), Rows.lines(rows).get(Rows.lines(rows).size() - 1).msg());

        rows.add(writer.attach(Rows.GOAL_STATUS, goal("挖铁", true, null, true)));
        assertNull(Rows.goal(open(rows).goal()), "a cleared goal is no goal");
    }

    @Test
    void aHoldOfHerBodyIsAMarkInThePanelsViewAtItsOwnRowAndNotInTheContext() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = write(writer, USER);
        JsonObject fields = new JsonObject();
        fields.addProperty("since", 1200L);
        rows.add(writer.attach(Rows.BODY_HELD, fields));
        rows.addAll(write(writer, REPLY));

        List<Rows.Line> lines = Rows.lines(rows);

        assertEquals(List.of(USER, new ConvoState.Msg.User(Rows.BODY_HELD_MARK), REPLY), lines.stream().map(Rows.Line::msg).toList());
        assertTrue(Rows.isMark(Rows.BODY_HELD_MARK) && !Rows.isMark("[numen:body-held] 打完回来"));
        assertEquals(1200L, Rows.attached(lines.get(1).rows().get(0), Rows.BODY_HELD).get("since").getAsLong());
        assertNull(Rows.attached(lines.get(0).rows().get(0), Rows.BODY_HELD));
        assertEquals(List.of(USER, REPLY), Rows.replay(open(rows).rows(), open(rows).last()).context());
    }

    @Test
    void theGoalOutlivesACompaction() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = write(writer, USER, REPLY);
        rows.add(writer.attach(Rows.GOAL_STATUS, goal("挖铁", false, null, true)));
        rows.addAll(writer.compact("[摘要]", 0, null));

        assertEquals("挖铁", Rows.goal(open(rows).goal()).condition());
    }

    @Test
    void aRowOfAnUnknownTypeIsSkippedAndStaysInTheFile() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = write(writer, USER);
        JsonObject plugin = new JsonObject();
        plugin.addProperty("type", "someplugin:note");
        plugin.addProperty("uuid", "x");
        rows.add(plugin);
        rows.addAll(writer.write(REPLY));

        assertEquals(List.of(USER, REPLY), context(rows));
        assertEquals(List.of(USER, REPLY), shown(rows));
        assertEquals(3, open(rows).rows().size(), "nothing is dropped from what is handed over");
    }

    @Test
    void aUserRowRecordsWhoSaidItAndAReplyDoesNot() {
        Rows.Writer writer = new Rows.Writer("1.0");
        ConvoState.Msg said = new ConvoState.Msg.User("<query>去挖点铁</query>", false, "player@ab12cd");
        List<JsonObject> rows = new ArrayList<>(writer.write(said));
        rows.addAll(writer.write(REPLY));

        assertFalse(rows.get(0).has("conv"), "rows no longer carry a conversation stamp");
        assertEquals("player@ab12cd", rows.get(0).get("from").getAsString());
        assertFalse(rows.get(1).has("from"));
        assertEquals(said, context(rows).get(0), "who said it comes back with the words");
        assertTrue(Rows.lines(rows).get(0).ts() > 0);
    }

    @Test
    void aUserRowKeepsThePicturesAttachedToTheWords() {
        ConvoState.Msg said = new ConvoState.Msg.User("<query>看这个</query>", false, "player@ab12cd",
                List.of(new PictureRef("p1", "image/png"), new PictureRef("p2", "image/jpeg")));
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = new ArrayList<>(writer.write(said));

        assertEquals(said, context(rows).get(0));
        assertEquals(said, shown(rows).get(0));
        assertEquals("p1", rows.get(0).getAsJsonArray("pictures").get(0).getAsJsonObject().get("id").getAsString());
    }

    @Test
    void aUserRowWithoutPicturesWritesNoPicturesField() {
        Rows.Writer writer = new Rows.Writer("1.0");
        List<JsonObject> rows = new ArrayList<>(writer.write(USER));

        assertFalse(rows.get(0).has("pictures"), "an old row stays byte-for-byte what it was");
        assertEquals(List.of(), ((ConvoState.Msg.User) context(rows).get(0)).pictures());
    }

    /** Rows written before the stamp was dropped keep it inside the stored JSON; reading ignores it. */
    @Test
    void aStoredRowThatStillCarriesConvLoadsAndShowsNormally() {
        Rows.Writer writer = new Rows.Writer("1.0");
        ConvoState.Msg said = new ConvoState.Msg.User("<query>去挖点铁</query>", false, "player@ab12cd");
        List<JsonObject> rows = new ArrayList<>(writer.write(said));
        rows.addAll(writer.write(REPLY));
        rows.forEach(row -> row.addProperty("conv", "G"));

        assertEquals(List.of(said, REPLY), context(rows));
        assertEquals(2, Rows.lines(rows).size());
    }

    @Test
    void multipleThinkingBlocksRoundTripWithPairedSignatures() {
        JsonObject block1 = new JsonObject();
        block1.addProperty("type", "thinking");
        block1.addProperty("thinking", "first");
        block1.addProperty("signature", "sig-1");
        JsonObject block2 = new JsonObject();
        block2.addProperty("type", "thinking");
        block2.addProperty("thinking", "second");
        block2.addProperty("signature", "sig-2");
        com.google.gson.JsonArray blocks = new com.google.gson.JsonArray();
        blocks.add(block1);
        blocks.add(block2);
        JsonObject extras = new JsonObject();
        extras.add(AnthropicProvider.THINKING_BLOCKS_KEY, blocks);
        extras.addProperty("other", "kept");
        ConvoState.Msg multi = new ConvoState.Msg.Assistant(
                new AssistantTurn("done", List.of(), extras, "firstsecond", "anthropic/vendor/model"));

        List<JsonObject> rows = write(new Rows.Writer("1.0"), USER, multi);
        assertEquals(List.of(USER, multi), context(rows));
        assertEquals("sig-1", rows.get(1).getAsJsonObject("message").getAsJsonArray("content")
                .get(0).getAsJsonObject().get("signature").getAsString());
        assertEquals("sig-2", rows.get(2).getAsJsonObject("message").getAsJsonArray("content")
                .get(0).getAsJsonObject().get("signature").getAsString());
        assertFalse(rows.get(1).getAsJsonObject("extras").has(AnthropicProvider.THINKING_BLOCKS_KEY));
    }

    @Test
    void legacySingleThinkingRowWithExtraSignatureStillLoads() {
        JsonObject legacy = new JsonObject();
        legacy.addProperty("type", Rows.ASSISTANT);
        legacy.addProperty("uuid", "a1");
        legacy.addProperty("timestamp", "2026-01-01T00:00:00Z");
        JsonObject extras = new JsonObject();
        extras.addProperty(AnthropicProvider.SIGNATURE_KEY, "legacy-sig");
        legacy.add("extras", extras);
        JsonObject thinking = new JsonObject();
        thinking.addProperty("type", "thinking");
        thinking.addProperty("thinking", "old thought");
        com.google.gson.JsonArray content = new com.google.gson.JsonArray();
        content.add(thinking);
        JsonObject message = new JsonObject();
        message.addProperty("id", "msg_legacy");
        message.add("content", content);
        legacy.add("message", message);

        ConvoState.Msg.Assistant read = (ConvoState.Msg.Assistant) context(List.of(legacy)).get(0);
        assertEquals("old thought", read.turn().reasoning());
        assertEquals("legacy-sig", read.turn().extras().get(AnthropicProvider.SIGNATURE_KEY).getAsString());
    }

    @Test
    void malformedUserContentAndErrorArgsDoNotThrow() {
        JsonObject badUser = new JsonObject();
        badUser.addProperty("type", Rows.USER);
        badUser.addProperty("uuid", "u1");
        badUser.addProperty("timestamp", "2026-01-01T00:00:00Z");
        JsonObject userMsg = new JsonObject();
        JsonObject objContent = new JsonObject();
        objContent.addProperty("unexpected", true);
        userMsg.add("content", objContent);
        badUser.add("message", userMsg);

        JsonObject badErr = new JsonObject();
        badErr.addProperty("type", Rows.ASSISTANT);
        badErr.addProperty("uuid", "e1");
        badErr.addProperty("timestamp", "2026-01-01T00:00:00Z");
        badErr.addProperty("isApiErrorMessage", true);
        badErr.addProperty("code", "err.test");
        com.google.gson.JsonArray args = new com.google.gson.JsonArray();
        args.add("ok");
        args.add(com.google.gson.JsonNull.INSTANCE);
        args.add(new JsonObject());
        badErr.add("args", args);
        JsonObject errMsg = new JsonObject();
        errMsg.add("content", new com.google.gson.JsonArray());
        badErr.add("message", errMsg);

        List<ConvoState.Msg> replayed = context(List.of(badUser, badErr));
        assertEquals("{\"unexpected\":true}", ((ConvoState.Msg.User) replayed.get(0)).content());
        assertEquals(List.of("ok", "", "{}"), ((ConvoState.Msg.Halt) replayed.get(1)).args());
    }

    private static JsonObject goal(String condition, boolean met, String reason, boolean sentinel) {
        JsonObject o = new JsonObject();
        o.addProperty("condition", condition);
        o.addProperty("met", met);
        if (reason != null) {
            o.addProperty("reason", reason);
        }
        if (sentinel) {
            o.addProperty("sentinel", true);
        }
        return o;
    }
}
