package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.catalog.Api;
import com.dwinovo.numen.api.agent.catalog.ThinkingLevel;
import com.dwinovo.numen.api.agent.catalog.ThinkingTable;
import com.dwinovo.numen.api.agent.provider.AnthropicCompat;
import com.dwinovo.numen.api.agent.provider.Compats;
import com.dwinovo.numen.api.agent.provider.ModelSpec;
import com.dwinovo.numen.api.agent.provider.RequestOptions;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EndpointRedactionTest {

    @Test
    void llmEndpointToStringRedactsApiKey() {
        String secret = "sk-live-super-secret-value";
        LlmEndpoint withKey = new LlmEndpoint(
                "openai", "https://api.openai.com/v1", Map.of(), secret, "",
                new ModelSpec("gpt-4o", ThinkingTable.AUTO_ONLY, true, false), 128000,
                Compats.resolve(Api.CHAT, "openai", "gpt-4o", "https://api.openai.com/v1", ThinkingTable.AUTO_ONLY, null),
                RequestOptions.NONE, 16384, 20000);
        String text = withKey.toString();
        assertFalse(text.contains(secret), text);
        assertTrue(text.contains("apiKey=***"), text);

        LlmEndpoint emptyKey = LlmEndpoint.unresolved("");
        assertTrue(emptyKey.toString().contains("apiKey=,"), emptyKey.toString());

        LlmEndpoint nullKey = new LlmEndpoint(
                "openai", "https://api.openai.com/v1", Map.of(), null, "",
                new ModelSpec("gpt-4o", ThinkingTable.AUTO_ONLY, true, false), 128000,
                Compats.resolve(Api.CHAT, "openai", "gpt-4o", "https://api.openai.com/v1", ThinkingTable.AUTO_ONLY, null),
                RequestOptions.NONE, 16384, 20000);
        assertTrue(nullKey.toString().contains("apiKey=,"), nullKey.toString());

        LlmEndpoint blankKey = new LlmEndpoint(
                "openai", "https://api.openai.com/v1", Map.of(), "   ", "",
                new ModelSpec("gpt-4o", ThinkingTable.AUTO_ONLY, true, false), 128000,
                Compats.resolve(Api.CHAT, "openai", "gpt-4o", "https://api.openai.com/v1", ThinkingTable.AUTO_ONLY, null),
                RequestOptions.NONE, 16384, 20000);
        assertTrue(blankKey.toString().contains("apiKey=,"), blankKey.toString());
    }

    @Test
    void connectionProfileToStringRedactsApiKey() {
        String secret = "sk-profile-super-secret-value";
        ConnectionProfile withKey = new ConnectionProfile(
                "openai", "chat", "gpt-4o", secret, "", "", ThinkingLevel.AUTO, 0, null, 0, null, 0, 0);
        String text = withKey.toString();
        assertFalse(text.contains(secret), text);
        assertTrue(text.contains("apiKey=***"), text);

        ConnectionProfile blankKey = withKey.withApiKey("   ");
        assertTrue(blankKey.toString().contains("apiKey=,"), blankKey.toString());

        ConnectionProfile nullKey = withKey.withApiKey(null);
        assertTrue(nullKey.toString().contains("apiKey=,"), nullKey.toString());
    }

    @Test
    void toStringRedactsBaseUrlProxyAndSensitiveHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer header-secret-1");
        headers.put("X-Api-Key", "header-secret-2");
        headers.put("API-KEY", "header-secret-3");
        headers.put("Cookie", "session=header-secret-4");
        headers.put("Proxy-Authorization", "Basic header-secret-5");
        headers.put("X-Title", "Numen");
        String baseUrl = "https://alice:urlpass@api.example.com/v1?api_key=querysecret#fragsecret";
        String proxy = "http://bob:proxypass@proxy.local:8080";

        LlmEndpoint endpoint = new LlmEndpoint(
                "openai", baseUrl, headers, "sk-key", proxy,
                new ModelSpec("gpt-4o", ThinkingTable.AUTO_ONLY, true, false), 128000,
                Compats.resolve(Api.CHAT, "openai", "gpt-4o", "https://api.example.com/v1", ThinkingTable.AUTO_ONLY, null),
                RequestOptions.NONE, 16384, 20000);
        String epText = endpoint.toString();
        assertFalse(epText.contains("urlpass"), epText);
        assertFalse(epText.contains("querysecret"), epText);
        assertFalse(epText.contains("fragsecret"), epText);
        assertFalse(epText.contains("proxypass"), epText);
        for (int i = 1; i <= 5; i++) {
            assertFalse(epText.contains("header-secret-" + i), epText);
        }
        assertTrue(epText.contains("baseUrl=https://***@api.example.com/v1"), epText);
        assertTrue(epText.contains("proxy=http://***@proxy.local:8080"), epText);
        assertTrue(epText.contains("Authorization=***"), epText);
        assertTrue(epText.contains("X-Api-Key=***"), epText);
        assertTrue(epText.contains("API-KEY=***"), epText);
        assertTrue(epText.contains("Cookie=***"), epText);
        assertTrue(epText.contains("Proxy-Authorization=***"), epText);
        assertTrue(epText.contains("X-Title=Numen"), epText);

        ConnectionProfile profile = new ConnectionProfile(
                "openai", "chat", "gpt-4o", "sk-key", baseUrl, proxy, ThinkingLevel.AUTO, 0, null, 0, null, 0, 0);
        String profText = profile.toString();
        assertFalse(profText.contains("urlpass"), profText);
        assertFalse(profText.contains("querysecret"), profText);
        assertFalse(profText.contains("fragsecret"), profText);
        assertFalse(profText.contains("proxypass"), profText);
        assertTrue(profText.contains("baseUrl=https://***@api.example.com/v1"), profText);
        assertTrue(profText.contains("proxy=http://***@proxy.local:8080"), profText);
    }

    @Test
    void optionsForAccountsForAnthropicBudgetHeadroom() {
        ThinkingTable table = ThinkingTable.parse(true,
                JsonParser.parseString("[{\"type\":\"effort\",\"values\":[\"low\",\"medium\",\"high\"]},"
                        + "{\"type\":\"budget_tokens\",\"min\":1024}]").getAsJsonArray(),
                32_768);
        ModelSpec model = new ModelSpec("claude-opus-4-5", table, true, false);
        AnthropicCompat compat = new AnthropicCompat(false, true);

        // Plenty of headroom: player maxTokens and thinking level stay unchanged.
        LlmEndpoint roomy = new LlmEndpoint("anthropic", "https://api.anthropic.com", Map.of(), "k", "",
                model, 100_000, compat, new RequestOptions(null, 4_096, ThinkingLevel.MEDIUM), 16_384, 20_000);
        RequestOptions roomyOpts = roomy.optionsFor(10_000);
        assertEquals(4_096, roomyOpts.maxTokens());
        assertEquals(ThinkingLevel.MEDIUM, roomyOpts.thinking());

        // Tight headroom: shrink maxTokens so input + maxTokens + budget fits with safety margin.
        LlmEndpoint tight = new LlmEndpoint("anthropic", "https://api.anthropic.com", Map.of(), "k", "",
                model, 32_000, compat, new RequestOptions(null, 8_192, ThinkingLevel.MEDIUM), 16_384, 20_000);
        RequestOptions tightOpts = tight.optionsFor(18_000);
        assertEquals(ThinkingLevel.MEDIUM, tightOpts.thinking());
        assertEquals(1_712, tightOpts.maxTokens());
        assertTrue(18_000 + tightOpts.maxTokens() + 8_192 <= 32_000);

        // Very tight headroom: budget itself does not fit, so thinking falls back to AUTO.
        LlmEndpoint cramped = new LlmEndpoint("anthropic", "https://api.anthropic.com", Map.of(), "k", "",
                model, 32_000, compat, new RequestOptions(null, 4_096, ThinkingLevel.HIGH), 16_384, 20_000);
        RequestOptions crampedOpts = cramped.optionsFor(24_000);
        assertEquals(ThinkingLevel.AUTO, crampedOpts.thinking());
        assertEquals(3_904, crampedOpts.maxTokens());
        assertTrue(24_000 + crampedOpts.maxTokens() <= 32_000);
    }
}
