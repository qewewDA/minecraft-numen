package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.catalog.Catalog;
import com.dwinovo.numen.api.agent.catalog.ModelsDev;
import com.dwinovo.numen.api.agent.catalog.ThinkingLevel;
import com.dwinovo.numen.api.agent.llm.ConvoState.Msg;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.IToolSpec;
import com.dwinovo.numen.api.agent.provider.LlmProvider;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HistoryProjectionTest {
    private static final Catalog CATALOG = new Catalog(ModelsDev.parse("""
            {"deepseek":{"name":"DeepSeek","npm":"@ai-sdk/openai-compatible","api":"https://api.deepseek.com",
              "models":{
                "deepseek-v4-flash":{"name":"V4 Flash","reasoning":true,"tool_call":true,
                  "reasoning_options":[{"type":"toggle"},{"type":"effort","values":["low","high","max"]}],
                  "limit":{"context":1000000,"output":393216}},
                "deepseek-v4-vision":{"name":"V4 Vision","reasoning":true,"tool_call":true,"attachment":true,
                  "modalities":{"input":["text","image"],"output":["text"]},
                  "reasoning_options":[{"type":"toggle"},{"type":"effort","values":["low","high","max"]}],
                  "limit":{"context":1000000,"output":393216}}}}}
            """));

    private static LlmEndpoint endpoint(int saver, ThinkingLevel level) {
        return endpoint(saver, level, false);
    }

    private static LlmEndpoint endpoint(int saver, ThinkingLevel level, boolean images) {
        String modelId = images ? "deepseek-v4-vision" : "deepseek-v4-flash";
        return EndpointResolver.resolve(new ConnectionProfile("deepseek", null, modelId, "",
                null, null, level, 100_000, null, 90_000, null, 0, 0, saver), CATALOG, "");
    }

    private static JsonObject request(LlmEndpoint endpoint, ThinkingBudget budget, List<Msg> messages) {
        return NumenLlmClient.forEndpoint(endpoint).requestBody(messages, Pictures.NONE, List.of(), "", "test", budget);
    }

    @Test
    void adaptiveDeepSeekUsesPerRequestEffortWithoutOverridingFixedChoicesOrWindow() {
        LlmEndpoint adaptive = endpoint(1, ThinkingLevel.ADAPTIVE);
        List<Msg> history = List.of(new Msg.User("mine"));
        JsonObject normal = request(adaptive, ThinkingBudget.NORMAL, history);
        assertEquals("enabled", normal.getAsJsonObject("thinking").get("type").getAsString());
        assertEquals("low", normal.get("reasoning_effort").getAsString());
        assertEquals("high", request(adaptive, ThinkingBudget.REPLAN, history).get("reasoning_effort").getAsString());
        JsonObject routine = request(adaptive, ThinkingBudget.CONTINUE, history);
        assertEquals("disabled", routine.getAsJsonObject("thinking").get("type").getAsString());
        assertFalse(routine.has("reasoning_effort"));
        assertEquals(10_904, adaptive.optionsFor(85_000, ThinkingBudget.CONTINUE).maxTokens());
        assertEquals(ThinkingLevel.ADAPTIVE, adaptive.options().thinking());
        assertEquals("high", request(endpoint(1, ThinkingLevel.HIGH), ThinkingBudget.CONTINUE, history)
                .get("reasoning_effort").getAsString());
        assertFalse(request(endpoint(1, ThinkingLevel.AUTO), ThinkingBudget.REPLAN, history).has("thinking"));
    }

    private static List<Msg> history(LlmEndpoint endpoint, int count, int resultSize) {
        List<Msg> messages = new ArrayList<>();
        messages.add(new Msg.User("mine"));
        for (int i = 0; i < count; i++) {
            JsonObject extras = new JsonObject();
            extras.addProperty("reasoning_content", "x".repeat(1000));
            String id = "c" + i;
            messages.add(new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall(id, "Lua", "{}")),
                    extras, "original", endpoint.origin())));
            messages.add(new Msg.Tool(id, ToolOutcome.success("y".repeat(resultSize))));
        }
        return List.copyOf(messages);
    }

    private static AssistantTurn turn(List<Msg> msgs, int i) {
        return ((Msg.Assistant) msgs.get(i * 2 + 1)).turn();
    }

    private static int thoughtLength(List<Msg> msgs, int i) {
        return turn(msgs, i).extras().get("reasoning_content").getAsString().length();
    }

    private static int resultLength(List<Msg> msgs, int i) {
        return ToolOutcome.modelText(((Msg.Tool) msgs.get(i * 2 + 2)).content()).length();
    }

    @Test
    void trimsOldBatchesOnlyAndKeepsStoredMessagesAndSignedThoughts() {
        LlmEndpoint balanced = endpoint(1, ThinkingLevel.AUTO);
        List<Msg> raw = history(balanced, 12, 900);
        turn(raw, 1).extras().addProperty("signature", "signed");
        List<Msg> early = HistoryProjection.apply(raw.subList(0, 23), balanced, List.of());
        assertEquals(900, resultLength(early, 0));
        List<Msg> outbound = HistoryProjection.apply(raw, balanced, List.of());
        assertEquals(240, thoughtLength(outbound, 0));
        assertEquals("original", turn(outbound, 0).reasoning());
        assertSame(turn(raw, 1), turn(outbound, 1));
        assertEquals(240, thoughtLength(outbound, 7));
        assertEquals(1000, thoughtLength(outbound, 8));
        assertEquals(600, resultLength(outbound, 3));
        assertEquals(900, resultLength(outbound, 4));
        List<Msg> aggressive = HistoryProjection.apply(raw, endpoint(2, ThinkingLevel.AUTO), List.of());
        assertEquals(120, thoughtLength(aggressive, 0));
        assertEquals(300, resultLength(aggressive, 7));
        assertEquals(900, resultLength(aggressive, 8));
        assertEquals(1000, thoughtLength(raw, 0));
        assertEquals(900, resultLength(raw, 0));
        assertSame(raw, HistoryProjection.apply(raw, endpoint(0, ThinkingLevel.AUTO), List.of()));
    }

    @Test
    void capsEvenRecentResultsOnWireButKeepsFullToolDocumentation() {
        LlmEndpoint off = endpoint(0, ThinkingLevel.AUTO);
        List<Msg> raw = history(off, 1, 9000);
        assertEquals(8000, resultLength(HistoryProjection.apply(raw, off, List.of()), 0));
        String body = request(off, ThinkingBudget.NORMAL, raw).toString();
        assertTrue(body.contains("Tool result shortened"));
        assertFalse(body.contains("y".repeat(8001)));
        assertEquals(9000, resultLength(raw, 0));
        IToolSpec doc = new IToolSpec() {
            public String name() { return "Lua"; }
            public String description() { return "Full reference"; }
            public Map<String, Object> parameterSchema() { return Map.of(); }
            public boolean keepFullResult() { return true; }
        };
        assertSame(raw, HistoryProjection.apply(raw, off, List.of(doc)));
        String legacy = ToolOutcome.success("<functions expanded=\"yes\">" + "z".repeat(9000));
        assertSame(legacy, ToolOutcome.shorten(legacy, 300));
    }

    @Test
    void preservesPicturesFailureFlagsAndUtf16Pairs() {
        PictureRef ref = new PictureRef("pic", "image/png");
        String text = "xyz".repeat(500);
        String result = ToolOutcome.success(text, List.of(new KeptPicture(ref, "")));
        String shortened = ToolOutcome.shorten(result, 300);
        assertEquals(List.of(ref), ToolOutcome.pictures(shortened));
        assertFalse(ToolOutcome.failed(shortened));
        assertTrue(ToolOutcome.failed(ToolOutcome.shorten(ToolOutcome.failure(text), 300)));
        assertEquals("aaa..", HistoryProjection.shorten("aaa\ud83d\ude00bbbbbbbb", 6, ".."));
    }

    private static List<Msg> mixedHistory(LlmEndpoint ep) {
        JsonObject withData = new JsonObject();
        withData.addProperty("success", true);
        withData.addProperty("message", "d".repeat(1200));
        JsonObject extra = new JsonObject();
        extra.addProperty("kind", "report");
        JsonArray nums = new JsonArray();
        nums.add(1);
        nums.add(2);
        extra.add("values", nums);
        withData.add("data", extra);

        List<String> contents = List.of(
                ToolOutcome.success("short ok"),
                ToolOutcome.success("a".repeat(1200)),
                ToolOutcome.success("b".repeat(1200), List.of(new KeptPicture(new PictureRef("p1", "image/png"), ""))),
                ToolOutcome.success("with pic", List.of(new KeptPicture(new PictureRef("p2", "image/jpeg"), ""))),
                withData.toString(),
                ToolOutcome.failure("f".repeat(1200)),
                ToolOutcome.success("<functions expanded=\"yes\">" + "z".repeat(9000)),
                ToolOutcome.success("<skill_content name=\"s\">" + "k".repeat(9000)),
                "{\"notEnvelope\":true,\"payload\":\"" + "q".repeat(1200) + "\"}",
                "plain-".repeat(1600),
                "{\"success\":true,\"message\":\"" + "m".repeat(1200),
                ToolOutcome.success("tail".repeat(2500))
        );

        List<Msg> messages = new ArrayList<>();
        messages.add(new Msg.User("check everything"));
        for (int i = 0; i < contents.size(); i++) {
            JsonObject extras = new JsonObject();
            extras.addProperty("reasoning_content", "r".repeat(800));
            if (i == 1) {
                extras.addProperty("signature", "signed-block");
            }
            String id = "mix-" + i;
            messages.add(new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall(id, "Lua", "{}")),
                    extras, "orig-" + i, ep.origin())));
            messages.add(new Msg.Tool(id, contents.get(i)));
        }
        return List.copyOf(messages);
    }

    @Test
    void cacheMatchesUncachedPathByteForByteAcrossModesAndMixedHistory() {
        for (boolean images : new boolean[]{false, true}) {
            LlmEndpoint probe = endpoint(0, ThinkingLevel.AUTO, images);
            assertEquals(images, probe.model().images());
            for (int saver : new int[]{0, 1, 2}) {
                LlmEndpoint ep = endpoint(saver, ThinkingLevel.AUTO, images);
                NumenLlmClient client = NumenLlmClient.forEndpoint(ep);
                LlmProvider provider = client.provider();
                JsonArray toolList = provider.buildToolList(List.of());
                List<Msg> raw = mixedHistory(ep);
                List<Msg> forWire = ProtocolView.forWire(raw);

                List<Msg> sendableUncached = HistoryProjection.apply(forWire, ep, List.of(), null);
                List<JsonObject> wireUncached = WireHistory.of(sendableUncached, provider, ep, Pictures.NONE, null);
                int tokensUncached = CompactSplit.estimateTokens(sendableUncached, ep, null);
                int inputUncached = tokensUncached + CompactSplit.estimateText("sys")
                        + CompactSplit.estimateText(toolList.toString());
                JsonObject bodyUncached = provider.buildRequestBody(ep.model(), "sys", wireUncached, toolList,
                        ep.optionsFor(inputUncached, ThinkingBudget.NORMAL), "sess");

                ToolOutcome.Cache cache = new ToolOutcome.Cache();
                List<Msg> sendableCached = HistoryProjection.apply(forWire, ep, List.of(), cache);
                List<JsonObject> wireCached = WireHistory.of(sendableCached, provider, ep, Pictures.NONE, cache);
                int tokensCached = CompactSplit.estimateTokens(sendableCached, ep, cache);
                int inputCached = tokensCached + CompactSplit.estimateText("sys")
                        + CompactSplit.estimateText(toolList.toString());
                JsonObject bodyCached = provider.buildRequestBody(ep.model(), "sys", wireCached, toolList,
                        ep.optionsFor(inputCached, ThinkingBudget.NORMAL), "sess");

                assertEquals(sendableUncached, sendableCached);
                assertEquals(wireUncached.toString(), wireCached.toString());
                assertEquals(tokensUncached, tokensCached);
                assertEquals(bodyUncached.toString(), bodyCached.toString());
                assertEquals(bodyUncached.toString(),
                        client.requestBody(raw, Pictures.NONE, List.of(), "sys", "sess", ThinkingBudget.NORMAL).toString());
                assertTrue(cache.hitCount() > 0);
            }
        }
    }

    @Test
    void parsesEachJsonEnvelopeOncePerRequestPipeline() {
        JsonObject longMsgWithData = new JsonObject();
        longMsgWithData.addProperty("success", true);
        longMsgWithData.addProperty("message", "d".repeat(1200));
        longMsgWithData.addProperty("data", "meta-long");

        JsonObject shortMsgLargeEnvelope = new JsonObject();
        shortMsgLargeEnvelope.addProperty("success", true);
        shortMsgLargeEnvelope.addProperty("message", "short");
        shortMsgLargeEnvelope.addProperty("data", "x".repeat(400));

        List<String> envelopes = List.of(
                ToolOutcome.success("a".repeat(1200)),
                ToolOutcome.success("b".repeat(1200), List.of(new KeptPicture(new PictureRef("p1", "image/png"), ""))),
                longMsgWithData.toString(),
                shortMsgLargeEnvelope.toString(),
                ToolOutcome.failure("f".repeat(1200)),
                ToolOutcome.success("<functions expanded=\"yes\">" + "z".repeat(9000)),
                ToolOutcome.success("<skill_content name=\"s\">" + "k".repeat(9000)),
                ToolOutcome.success("s7"),
                ToolOutcome.success("s8", List.of(new KeptPicture(new PictureRef("p2", "image/jpeg"), ""))),
                ToolOutcome.success("r".repeat(9000)),
                ToolOutcome.success("s10"),
                ToolOutcome.failure("s11")
        );

        for (boolean images : new boolean[]{false, true}) {
            LlmEndpoint ep = endpoint(2, ThinkingLevel.AUTO, images);
            assertEquals(images, ep.model().images());
            List<Msg> messages = new ArrayList<>();
            messages.add(new Msg.User("run"));
            for (int i = 0; i < envelopes.size(); i++) {
                String id = "e" + i;
                messages.add(new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall(id, "Lua", "{}")),
                        new JsonObject(), "", ep.origin())));
                messages.add(new Msg.Tool(id, envelopes.get(i)));
            }

            ToolOutcome.Cache cache = new ToolOutcome.Cache();
            LlmProvider provider = NumenLlmClient.forEndpoint(ep).provider();
            List<Msg> sendable = HistoryProjection.apply(ProtocolView.forWire(messages), ep, List.of(), cache);
            WireHistory.of(sendable, provider, ep, Pictures.NONE, cache);
            CompactSplit.estimateTokens(sendable, ep, cache);

            assertEquals(envelopes.size(), cache.parseCount());
            assertTrue(cache.hitCount() > 0);
            assertTrue(ToolOutcome.modelText(((Msg.Tool) sendable.get(2)).content()).contains("Tool result shortened"));
            assertTrue(ToolOutcome.modelText(((Msg.Tool) sendable.get(20)).content()).contains("Tool result shortened"));
        }
    }

    @Test
    void separateCachesStayIsolatedAndNeverMutateOriginalToolMessages() {
        LlmEndpoint ep = endpoint(2, ThinkingLevel.AUTO);
        String originalLong = ToolOutcome.success("first-" + "a".repeat(9000));
        String replacement = ToolOutcome.success("second", List.of(new KeptPicture(new PictureRef("p9", "image/png"), "")));

        List<Msg> first = List.of(
                new Msg.User("one"),
                new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall("same", "Lua", "{}")),
                        new JsonObject(), "", ep.origin())),
                new Msg.Tool("same", originalLong)
        );
        List<Msg> second = List.of(
                new Msg.User("two"),
                new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall("same", "Lua", "{}")),
                        new JsonObject(), "", ep.origin())),
                new Msg.Tool("same", replacement)
        );

        LlmProvider provider = NumenLlmClient.forEndpoint(ep).provider();
        ToolOutcome.Cache cache1 = new ToolOutcome.Cache();
        List<Msg> s1 = HistoryProjection.apply(ProtocolView.forWire(first), ep, List.of(), cache1);
        String w1 = WireHistory.of(s1, provider, ep, Pictures.NONE, cache1).toString();
        CompactSplit.estimateTokens(s1, ep, cache1);

        ToolOutcome.Cache cache2 = new ToolOutcome.Cache();
        List<Msg> s2 = HistoryProjection.apply(ProtocolView.forWire(second), ep, List.of(), cache2);
        String w2 = WireHistory.of(s2, provider, ep, Pictures.NONE, cache2).toString();
        CompactSplit.estimateTokens(s2, ep, cache2);

        assertTrue(w1.contains("first-"));
        assertFalse(w1.contains("second"));
        assertTrue(w2.contains("second"));
        assertFalse(w2.contains("first-"));
        assertEquals(originalLong, ((Msg.Tool) first.get(2)).content());
        assertEquals(replacement, ((Msg.Tool) second.get(2)).content());
        assertEquals(1, cache1.parseCount());
        assertEquals(1, cache2.parseCount());
    }

    @Test
    void truncatedNonEnvelopeJsonStartingWithBraceCachesShortenedHead() {
        LlmEndpoint ep = endpoint(2, ThinkingLevel.AUTO);
        String halfJson = "{\"notEnvelope\":true,\"payload\":\"" + "j".repeat(9000);
        List<Msg> messages = List.of(
                new Msg.User("inspect"),
                new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall("hj-1", "Lua", "{}")),
                        new JsonObject(), "", ep.origin())),
                new Msg.Tool("hj-1", halfJson)
        );

        LlmProvider provider = NumenLlmClient.forEndpoint(ep).provider();
        ToolOutcome.Cache cache = new ToolOutcome.Cache();
        List<Msg> sendable = HistoryProjection.apply(ProtocolView.forWire(messages), ep, List.of(), cache);
        String shortened = ((Msg.Tool) sendable.get(2)).content();
        assertTrue(shortened.startsWith("{"));
        assertTrue(shortened.contains("Tool result shortened"));

        int parsesAfterProjection = cache.parseCount();
        int hitsAfterProjection = cache.hitCount();
        assertEquals(1, parsesAfterProjection);

        List<JsonObject> wire = WireHistory.of(sendable, provider, ep, Pictures.NONE, cache);
        int tokens = CompactSplit.estimateTokens(sendable, ep, cache);
        assertTrue(tokens > 0);
        assertEquals(parsesAfterProjection, cache.parseCount(),
                "head of truncated non-envelope JSON must be cached without re-parsing");
        assertTrue(cache.hitCount() > hitsAfterProjection,
                "WireHistory and CompactSplit must hit cached head");

        List<Msg> sendableUncached = HistoryProjection.apply(ProtocolView.forWire(messages), ep, List.of(), null);
        List<JsonObject> wireUncached = WireHistory.of(sendableUncached, provider, ep, Pictures.NONE, null);
        int tokensUncached = CompactSplit.estimateTokens(sendableUncached, ep, null);
        assertEquals(sendableUncached, sendable);
        assertEquals(wireUncached.toString(), wire.toString());
        assertEquals(tokensUncached, tokens);
    }

    @Test
    void modelTextBeforeShortenMatchesUncachedPathByteForByte() {
        JsonObject shortMsgLargeEnvelope = new JsonObject();
        shortMsgLargeEnvelope.addProperty("success", true);
        shortMsgLargeEnvelope.addProperty("message", "short");
        shortMsgLargeEnvelope.addProperty("data", "x".repeat(400));

        JsonObject exactLimitEnvelope = new JsonObject();
        exactLimitEnvelope.addProperty("success", true);
        exactLimitEnvelope.addProperty("message", "e".repeat(300));
        exactLimitEnvelope.addProperty("data", "y".repeat(200));

        JsonObject longEnvelopeWithData = new JsonObject();
        longEnvelopeWithData.addProperty("success", false);
        longEnvelopeWithData.addProperty("message", "d".repeat(1200));
        longEnvelopeWithData.addProperty("data", "keep-me");
        longEnvelopeWithData.add("pictures", PictureRefs.write(List.of(new PictureRef("p7", "image/png"))));

        String legacyFunctions = ToolOutcome.success("<functions expanded=\"yes\">" + "z".repeat(900));
        String legacySkill = "<skill_content name=\"s\">" + "k".repeat(900);
        String halfJson = "{\"notEnvelope\":true,\"payload\":\"" + "m".repeat(900);
        String shortPlain = "ok";

        List<String> shortCircuitCases = List.of(
                shortMsgLargeEnvelope.toString(),
                exactLimitEnvelope.toString(),
                legacyFunctions,
                legacySkill
        );
        for (String sample : shortCircuitCases) {
            ToolOutcome.Cache cache = new ToolOutcome.Cache();
            String uncachedText = ToolOutcome.modelText(sample);
            String uncachedShort = ToolOutcome.shorten(sample, 300);

            String cachedText = ToolOutcome.modelText(sample, cache);
            int parsesAfterText = cache.parseCount();
            int hitsAfterText = cache.hitCount();
            String cachedShort = ToolOutcome.shorten(sample, 300, cache);

            assertEquals(uncachedText, cachedText);
            assertEquals(uncachedShort, cachedShort);
            assertEquals(sample, cachedShort);
            assertEquals(parsesAfterText, cache.parseCount(), "safe cached entry should short-circuit without re-parsing");
            assertEquals(hitsAfterText + 1, cache.hitCount());
        }

        List<String> otherCases = List.of(longEnvelopeWithData.toString(), halfJson, shortPlain);
        for (String sample : otherCases) {
            ToolOutcome.Cache cache = new ToolOutcome.Cache();
            assertEquals(ToolOutcome.modelText(sample), ToolOutcome.modelText(sample, cache));
            assertEquals(ToolOutcome.shorten(sample, 300), ToolOutcome.shorten(sample, 300, cache));
        }

        // Verify truncated non-envelope head is cached even when modelText ran first.
        ToolOutcome.Cache headCache = new ToolOutcome.Cache();
        ToolOutcome.modelText(halfJson, headCache);
        String shortenedHead = ToolOutcome.shorten(halfJson, 300, headCache);
        int parsesBeforeHeadRead = headCache.parseCount();
        assertEquals(shortenedHead, ToolOutcome.modelText(shortenedHead, headCache));
        assertEquals(parsesBeforeHeadRead, headCache.parseCount());
    }

    @Test
    void repeatedProgramReceiptKeepsBothCallsAndOnlyFoldsExactSuccessfulText() {
        LlmEndpoint ep = endpoint(1, ThinkingLevel.AUTO);
        String text = "ok · 1 call · 1 s\n" + "east gate stock ".repeat(60);
        String success = ToolOutcome.success(text);
        List<Msg> rows = new ArrayList<>(history(ep, 2, 15));
        rows.set(2, new Msg.Tool("c0", success));
        rows.set(4, new Msg.Tool("c1", success));
        var sent = HistoryProjection.apply(rows, ep, List.of());
        assertSame(rows.get(2), sent.get(2));
        assertEquals("c1", ((Msg.Tool) sent.get(4)).toolCallId());
        assertTrue(((Msg.Tool) sent.get(4)).content().contains("identical"));
        assertEquals(success, ((Msg.Tool) rows.get(4)).content());
        assertSame(rows, HistoryProjection.apply(rows, endpoint(0, ThinkingLevel.AUTO), List.of()));
        int compact = NumenLlmClient.estimateInput(ep, rows, List.of(), "");
        int whole = NumenLlmClient.estimateInput(endpoint(0, ThinkingLevel.AUTO), rows, List.of(), "");
        assertTrue(compact < whole);
        rows.set(4, new Msg.Tool("c1", ToolOutcome.success(text + "changed")));
        assertSame(rows, HistoryProjection.apply(rows, ep, List.of()));
        rows.set(4, new Msg.Tool("c1", success));
        rows.add(3, new Msg.User("check again"));
        assertSame(rows, HistoryProjection.apply(rows, ep, List.of()));
        rows.remove(3);
        rows.set(3, new Msg.Assistant(new AssistantTurn("", List.of(new LlmToolCall("c1", "Lua", "{\"x\":2}")), null)));
        assertSame(rows, HistoryProjection.apply(rows, ep, List.of()));
        assertNull(ToolOutcome.repeatedReceipt(ToolOutcome.failure(text)));
        assertNull(ToolOutcome.repeatedReceipt(ToolOutcome.success(text + "\nstderr:\nworld changed")));
        assertNull(ToolOutcome.repeatedReceipt(ToolOutcome.success(text,
                List.of(new KeptPicture(new PictureRef("picture", "image/png"), "")))));
    }

}
