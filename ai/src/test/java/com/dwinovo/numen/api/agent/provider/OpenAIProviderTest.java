package com.dwinovo.numen.api.agent.provider;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAIProvider 与 ChatCacheControl 的畸形 JSON 防御、孤儿工具调用过滤与按 index 排序测试。
 */
class OpenAIProviderTest {

    private static JsonObject json(String raw) {
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Test
    void malformedChoicesFinishReasonAndIndexAreHandledSafely() {
        OpenAIProvider p = Wire.chat();
        assertThrows(IllegalArgumentException.class, () -> p.parseResponseBody(json("{\"choices\":\"nope\"}")));
        assertThrows(IllegalArgumentException.class, () -> p.parseResponseBody(json("{\"choices\":[{\"message\":\"bad\"}]}")));

        StreamAccumulator acc = new StreamAccumulator();
        p.accumulateChunk(json("{\"choices\":{}}"), acc);
        p.accumulateChunk(json("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":\"bad\",\"id\":\"c1\",\"function\":{\"name\":\"look\",\"arguments\":\"{}\"}}]},\"finish_reason\":{\"nested\":true}}]}"), acc);
        p.accumulateChunk(json("{\"choices\":[{\"delta\":{},\"finish_reason\":\"tool_calls\"}]}"), acc);

        AssistantTurn turn = p.finalizeStream(acc);
        assertEquals(1, turn.toolCalls().size());
        assertEquals("look", turn.toolCalls().get(0).name());
        assertEquals("tool_calls", acc.finishReason);
    }

    @Test
    void mergeAdjacentUsersHandlesMissingOrNonStringRoleAndContent() {
        OpenAIProvider p = Wire.chat();
        JsonObject imgUser = p.buildUserMessage("img", List.of(new Picture("image/png", new byte[]{1})));
        JsonObject noRole = json("{\"content\":\"orphan\"}");
        JsonObject objContentUser = json("{\"role\":\"user\",\"content\":{\"x\":1}}");

        JsonObject body = Wire.body(p, Wire.PLAIN, null, List.of(imgUser, noRole, objContentUser), RequestOptions.NONE);
        JsonArray msgs = body.getAsJsonArray("messages");
        assertEquals(3, msgs.size());

        JsonObject mergedBody = Wire.body(p, Wire.PLAIN, null, List.of(imgUser, objContentUser), RequestOptions.NONE);
        JsonArray mergedMsgs = mergedBody.getAsJsonArray("messages");
        assertEquals(1, mergedMsgs.size());
        JsonArray parts = mergedMsgs.get(0).getAsJsonObject().getAsJsonArray("content");
        assertEquals("{\"x\":1}", parts.get(parts.size() - 1).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void orphanToolCallDeltasAreFilteredAndValidCallsSortedByIndex() {
        OpenAIProvider p = Wire.chat();
        StreamAccumulator acc = new StreamAccumulator();
        p.accumulateChunk(json("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":2,\"id\":\"c2\",\"function\":{\"name\":\"dig\",\"arguments\":\"{\\\"d\\\":2}\"}},"
                + "{\"index\":1,\"function\":{\"arguments\":\"{\\\"orphan\\\":true}\"}},"
                + "{\"index\":3,\"id\":\"c3\"},"
                + "{\"index\":0,\"id\":\"c0\",\"function\":{\"name\":\"look\",\"arguments\":\"{\\\"l\\\":0}\"}}"
                + "]},\"finish_reason\":\"tool_calls\"}]}"), acc);

        AssistantTurn turn = p.finalizeStream(acc);
        assertEquals(2, turn.toolCalls().size());
        assertEquals("look", turn.toolCalls().get(0).name());
        assertEquals("c0", turn.toolCalls().get(0).id());
        assertEquals("dig", turn.toolCalls().get(1).name());
        assertEquals("c2", turn.toolCalls().get(1).id());
    }

    @Test
    void chatCacheControlSkipsNonObjectPartsAndToolsSafely() {
        JsonArray msgs = JsonParser.parseString("["
                + "\"str-entry\","
                + "{\"role\":\"user\",\"content\":[\"bad\",{\"type\":123},{\"type\":\"text\",\"text\":\"ok\"}]}"
                + "]").getAsJsonArray();
        JsonArray marked = ChatCacheControl.markMessages(msgs);
        JsonObject lastPart = marked.get(1).getAsJsonObject().getAsJsonArray("content").get(2).getAsJsonObject();
        assertTrue(lastPart.has("cache_control"));

        JsonArray tools = JsonParser.parseString("[\"not-an-object\"]").getAsJsonArray();
        assertEquals(1, ChatCacheControl.markLastTool(tools).size());
    }

    @Test
    void nonIntegerAndOverflowToolCallIndexDefaultSafelyToZero() {
        OpenAIProvider p = Wire.chat();
        StreamAccumulator acc = new StreamAccumulator();
        p.accumulateChunk(json("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":1.5,\"id\":\"c1\",\"function\":{\"name\":\"look\",\"arguments\":\"{\\\"a\\\":\"}}"
                + "]},\"finish_reason\":null}]}"), acc);
        p.accumulateChunk(json("{\"choices\":[{\"delta\":{\"tool_calls\":["
                + "{\"index\":999999999999,\"function\":{\"arguments\":\"1}\"}}"
                + "]},\"finish_reason\":\"tool_calls\"}]}"), acc);

        AssistantTurn turn = p.finalizeStream(acc);
        assertEquals(1, turn.toolCalls().size());
        assertEquals("look", turn.toolCalls().get(0).name());
        assertEquals("{\"a\":1}", turn.toolCalls().get(0).arguments());
    }
}
