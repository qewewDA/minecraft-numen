package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.agent.provider.LlmProvider;
import com.dwinovo.numen.api.home.Home;
import com.dwinovo.numen.api.keys.Keychain;
import com.dwinovo.numen.api.keys.Keys;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.library.LibraryHub;
import com.dwinovo.numen.api.library.Switches;
import com.dwinovo.numen.api.store.Io;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class Token3ProfilesTest {
    private static final ModelCatalog CATALOG = new ModelCatalog(() -> null);

    private static Path bind(Path root, String profile) throws IOException {
        String who = UUID.randomUUID().toString();
        Path old = Files.createDirectories(root.resolve("companions").resolve(who)).resolve(Bindings.FILE);
        Files.writeString(old, "{\"provider\":\"" + profile + "\"}");
        return root.resolve("client/companions").resolve(who).resolve(Bindings.FILE);
    }

    /** 从新库和钥匙串重读，连同用户实际会选到的密钥一起验证。 */
    private static ProviderLibrary migrate(Path root, String rows) throws IOException {
        Files.writeString(root.resolve("providers.json"), "{\"entries\":[" + rows + "]}");
        Path client = root.resolve("client");
        Token3Profiles.migrate(client, CATALOG);
        Io io = Io.direct(e -> { throw e; });
        var hub = LibraryHub.local(new Home(client.resolve("library"), io), Switches.inMemory(), List.of(), Set.of());
        return new ProviderLibrary(hub.library(ProviderLibrary.KIND),
                new Keys(new Keychain(new Home(client, io))), CATALOG);
    }

    @ParameterizedTest
    @CsvSource({
            "openai, openai, gpt-5.5, https://api.openai.com/v1/chat/completions",
            "anthropic, anthropic, claude-opus-4-5, https://api.anthropic.com/v1/messages",
            "deepseek, deepseek, deepseek-v4-pro, https://api.deepseek.com/beta/chat/completions",
            "moonshot, moonshotai, kimi-k2.6, https://api.moonshot.ai/v1/chat/completions",
            "zhipu, zhipuai, glm-5.2, https://open.bigmodel.cn/api/paas/v4/chat/completions",
            "siliconflow, siliconflow-cn, deepseek-ai/DeepSeek-V4-Pro, https://api.siliconflow.cn/v1/chat/completions",
            "minimax, minimax, MiniMax-M3, https://api.minimax.io/v1/chat/completions",
            "volcengine, volcengine, doubao-seed-2-0-pro-260215, https://ark.cn-beijing.volces.com/api/v3/chat/completions",
            "dashscope, alibaba-cn, qwen3.6-plus, https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            "openrouter, openrouter, deepseek/deepseek-v4-pro, https://openrouter.ai/api/v1/chat/completions",
            "gemini, google, gemini-3.5-flash, https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            "grok, xai, grok-4.3, https://api.x.ai/v1/chat/completions",
            "ollama, token3_prov_a, example, http://localhost:11434/v1/chat/completions",
            "lmstudio, token3_prov_a, example, http://localhost:1234/v1/chat/completions",
            "vllm, token3_prov_a, example, http://localhost:8000/v1/chat/completions"
    })
    void preservesToken3RouteAndBinding(String old, String service, String model, String url,
                                       @TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":"%s","model":"%s","base_url":"  ","api_key":"test-only"}
                """.formatted(old, model));
        var endpoint = library.resolve("my:prov_a");
        assertEquals(service, endpoint.providerId());
        assertEquals(model, endpoint.model().id());
        assertEquals(url, endpoint.baseUrl() + LlmProvider.of(endpoint.compat()).chatPath());
        assertEquals("test-only", endpoint.apiKey());
        assertEquals(Set.of(service), library.keys().keychain().services());
        assertEquals(EntryId.mine("prov_a"), Bindings.read(JsonParser.parseString(
                Files.readString(binding)).getAsJsonObject()).bound(Slot.PROVIDER));
    }

    @ParameterizedTest
    @CsvSource({"KiMi,moonshotai", "doubao,volcengine", "ark,volcengine", "qwen,alibaba-cn",
            "tongyi,alibaba-cn", "aliyun,alibaba-cn", "glm,zhipuai", "SILICON,siliconflow-cn",
            "openai-compatible,openai"})
    void acceptsToken3Aliases(String alias, String service, @TempDir Path root) throws Exception {
        var library = migrate(root, """
                {"id":"prov_a","provider":"%s","model":"m","api_key":"test-only"}
                """.formatted(alias));
        assertEquals(service, library.resolve("my:prov_a").providerId());
        assertEquals("test-only", library.key("my:prov_a"));
    }

    @Test void unknownProvidersStayIsolatedEvenWhenTheNewCatalogKnowsThem(@TempDir Path root) throws Exception {
        Path a = bind(root, "prov_a");
        Path b = bind(root, "prov_b");
        var library = migrate(root, """
                {"id":"prov_a","provider":"siliconflow-cn","model":"m","api_key":"unused"},
                {"id":"prov_b","provider":"unknown","model":"n","base_url":"https://example.org/v1","api_key":"unused"}
                """);
        assertFalse(library.resolve("my:prov_a").hasUrl());
        assertEquals("https://example.org/v1", library.resolve("my:prov_b").baseUrl());
        assertFalse(library.resolve("my:prov_a").hasApiKey());
        assertTrue(library.keys().keychain().services().isEmpty());
        assertFalse(Files.exists(a));
        assertFalse(Files.exists(b));
    }

    @Test void aKeylessRowCannotBorrowTheKeyOfAnotherRow(@TempDir Path root) throws Exception {
        Path a = bind(root, "prov_a");
        Path b = bind(root, "prov_b");
        var library = migrate(root, """
                {"id":"prov_a","provider":"deepseek","model":"one"},
                {"id":"prov_b","provider":"deepseek","model":"two","api_key":"second-only"}
                """);
        assertNull(library.key("my:prov_a"));
        assertFalse(Files.exists(a));
        assertEquals("second-only", library.key("my:prov_b"));
        assertTrue(Files.exists(b));
    }

    @Test void conflictingKeysCannotBindEitherProfile(@TempDir Path root) throws Exception {
        Path a = bind(root, "prov_a");
        Path b = bind(root, "prov_b");
        var library = migrate(root, """
                {"id":"prov_a","provider":"siliconflow","model":"one","api_key":"one"},
                {"id":"prov_b","provider":"silicon","model":"two","api_key":"two"}
                """);
        assertTrue(library.keys().keychain().services().isEmpty());
        assertFalse(Files.exists(a));
        assertFalse(Files.exists(b));
        assertNotEquals(library.get("my:prov_a").profile().provider(), library.get("my:prov_b").profile().provider());
    }

    @Test void existingKeysAndBindingsRemainOwnedByTheUser(@TempDir Path root) throws Exception {
        Path a = bind(root, "prov_a");
        Path b = bind(root, "prov_b");
        Files.createDirectories(b.getParent());
        Files.writeString(b, "{\"provider\":\"my:manual\"}");
        Path keys = Files.createDirectories(root.resolve("client/keys"));
        Files.writeString(keys.resolve("deepseek.key"), "current");
        Files.writeString(keys.resolve("token3_prov_a.key"), "unrelated");
        var library = migrate(root, """
                {"id":"prov_a","provider":"deepseek","model":"one","api_key":"legacy"},
                {"id":"prov_b","provider":"anthropic","model":"two","api_key":"two"}
                """);
        assertEquals("current", Files.readString(keys.resolve("deepseek.key")));
        assertEquals("unrelated", Files.readString(keys.resolve("token3_prov_a.key")));
        assertNull(library.key("my:prov_a"));
        assertFalse(Files.exists(a));
        assertEquals("{\"provider\":\"my:manual\"}", Files.readString(b));
    }

    @Test void otherNamespacesMustNotReceiveImportedCredentials(@TempDir Path root) throws Exception {
        Path space = Files.createDirectories(root.resolve("client/library/provider/other"));
        Files.writeString(space.resolve("manual.json"), """
                {"provider":"openai","model":"other","base_url":"https://example.org/v1"}
                """);
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":"openai","model":"m","api_key":"legacy"}
                """);
        assertNull(library.key("other:manual"));
        assertFalse(Files.exists(binding));
    }

    @Test void explicitOverridesKeepTheirOwnRouteAndKeyEvenOnThePresetHost(@TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_b");
        var library = migrate(root, """
                {"id":"prov_a","provider":"siliconflow","model":"a","api_key":"cn"},
                {"id":"prov_b","provider":"siliconflow","model":"b","base_url":"https://api.siliconflow.cn/tenant","api_key":"tenant"},
                {"id":"prov_c","provider":"siliconflow","model":"c","base_url":"https://api.siliconflow.com/v1","api_key":"global"}
                """);
        assertEquals("cn", library.keys().find("siliconflow-cn"));
        assertEquals("tenant", library.key("my:prov_b"));
        assertEquals("https://api.siliconflow.cn/tenant", library.resolve("my:prov_b").baseUrl());
        assertTrue(Files.exists(binding));
        assertEquals("global", library.key("my:prov_c"));
        assertEquals("https://api.siliconflow.com/v1", library.resolve("my:prov_c").baseUrl());
        assertNull(library.keys().find("siliconflow"));
    }

    @Test void anIdenticalExistingProfileIsNotProofOfAnImport(@TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_a");
        Path mine = Files.createDirectories(root.resolve("client/library/provider/my"));
        String existing = "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"m\","
                + "\"base_url\":\"https://api.deepseek.com/beta\",\"thinking\":\"adaptive\",\"name\":\"m\"}";
        Files.writeString(mine.resolve("prov_a.json"), existing);
        var library = migrate(root, """
                {"id":"prov_a","provider":"deepseek","model":"m","api_key":"legacy"}
                """);
        assertEquals(existing, Files.readString(mine.resolve("prov_a.json")));
        assertNull(library.key("my:prov_a"));
        assertFalse(Files.exists(binding));
    }

    @Test void duplicateIdsCannotActivateTheWrongRow(@TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":"openai","model":"a","api_key":"first"},
                {"id":"prov_A","provider":"deepseek","model":"b","api_key":"second"},
                {"id":"prov_b","provider":"anthropic","model":"c","api_key":"valid"}
                """);
        assertFalse(Files.exists(binding));
        assertEquals(Set.of("anthropic"), library.keys().keychain().services());
        assertEquals("valid", library.key("my:prov_b"));
    }

    @Test void previousImportMarkerMustNotTriggerASilentReimport(@TempDir Path root) throws Exception {
        Path marker = Files.createDirectories(root.resolve("client")).resolve(".token3-profiles-imported");
        Files.writeString(marker, "1");
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":"siliconflow","model":"m","api_key":"legacy"}
                """);
        assertEquals("1", Files.readString(marker));
        assertNull(library.get("my:prov_a"));
        assertTrue(library.keys().keychain().services().isEmpty());
        assertFalse(Files.exists(binding));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"v\":2,\"provider\":\"my:prov_a\"}", "{\"provider\":{\"id\":\"my:prov_a\"}}"})
    void aDeletedProfileMustNotBeReactivatedByAnExistingBinding(String current, @TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_b");
        Files.createDirectories(binding.getParent());
        Files.writeString(binding, current);
        var library = migrate(root, """
                {"id":"prov_a","provider":"deepseek","model":"one","api_key":"legacy"},
                {"id":"prov_b","provider":"openai","model":"two","api_key":"new"}
                """);
        assertEquals(current, Files.readString(binding));
        assertNull(library.get("my:prov_a"));
        assertEquals(Set.of("openai"), library.keys().keychain().services());
    }

    @Test void malformedProviderIdIsNotSilentlyCorrectedToAnotherService(@TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":" deepseek ","model":"m","api_key":"legacy"}
                """);
        assertNotNull(library.get("my:prov_a"));
        assertFalse(library.resolve("my:prov_a").hasUrl());
        assertTrue(library.keys().keychain().services().isEmpty());
        assertFalse(Files.exists(binding));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"base_url\":{}", "\"base_url\":\"https://user@example.org/v1\"",
            "\"base_url\":\"relative/path\"", "\"base_url\":\"http://example.org/v1\"",
            "\"base_url\":\"https://example.org/v1?key=legacy\"", "\"protocol\":\"unrecognized\"",
            "\"protocol\":\"responses\""})
    void ambiguousRoutesCannotActivateACredential(String field, @TempDir Path root) throws Exception {
        Path binding = bind(root, "prov_a");
        var library = migrate(root, """
                {"id":"prov_a","provider":"openai","model":"m","api_key":"legacy",%s}
                """.formatted(field));
        assertNotNull(library.get("my:prov_a"));
        assertFalse(Files.readString(root.resolve("client/library/provider/my/prov_a.json")).contains("legacy"));
        assertTrue(library.keys().keychain().services().isEmpty());
        assertFalse(Files.exists(binding));
    }

    @Test void migratesLocallyWithoutReplacingOrMixingKeys(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        String who = UUID.randomUUID().toString();
        Files.writeString(Files.createDirectories(root.resolve("companions").resolve(who)).resolve("binding.json"),
                "{\"provider\":\"prov_a\"}");
        String original = """
                {"entries":[
                {"id":"prov_a","provider":"deepseek","model":"deepseek-v4-pro","api_key":"only-in-keychain","reasoning_effort":"adaptive","max_out":7000,"token_saver":2},
                {"id":"prov_b","provider":"deepseek","model":"proxy","reasoning_effort":"auto","base_url":"https://example.org/v1","api_key":"other"},
                {"id":"../../bad","provider":"unsafe","model":"x","api_key":"skip"}]}
                """;
        Files.writeString(root.resolve("providers.json"), original);
        var catalog = new ModelCatalog(() -> null);
        Token3Profiles.migrate(client, catalog);
        Path profile = client.resolve("library/provider/my/prov_a.json");
        String data = Files.readString(profile);
        assertFalse(data.contains("only-in-keychain"));
        var loaded = ProviderLibrary.read(data);
        assertEquals(7000, loaded.maxTokens());
        assertEquals(2, loaded.tokenSaver());
        assertEquals("adaptive", loaded.thinking().id());
        assertEquals("other", Files.readString(client.resolve("keys/token3_prov_b.key")));
        assertEquals("adaptive", ProviderLibrary.read(Files.readString(profile.resolveSibling("prov_b.json"))).thinking().id());
        assertTrue(Files.readString(client.resolve("companions").resolve(who).resolve("binding.json")).contains("my:prov_a"));
        assertFalse(Files.exists(client.resolve("keys/unsafe.key")));
        Files.writeString(profile, "changed");
        Token3Profiles.migrate(client, catalog);
        assertEquals("changed", Files.readString(profile));
        assertEquals(original, Files.readString(root.resolve("providers.json")));
    }

    @Test void existingEndpointsDoNotAcquireALegacyKey(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        Path mine = Files.createDirectories(client.resolve("library/provider/my"));
        Files.writeString(mine.resolve("other.json"), """
                {"provider":"deepseek","model":"custom","base_url":"https://example.org/v1"}
                """);
        Files.writeString(mine.resolve("prov_b.json"), "{}");
        Files.writeString(root.resolve("providers.json"), """
                {"entries":[
                {"id":"prov_a","provider":"deepseek","model":"deepseek-v4-pro","api_key":"a"},
                {"id":"prov_b","provider":"custom","model":"m","base_url":"https://example.org/v1","api_key":"b"}]}
                """);
        Token3Profiles.migrate(client, new ModelCatalog(() -> null));
        assertEquals("adaptive", ProviderLibrary.read(Files.readString(mine.resolve("prov_a.json"))).thinking().id());
        assertFalse(Files.exists(client.resolve("keys/deepseek.key")));
        assertFalse(Files.exists(client.resolve("keys/token3_prov_b.key")));
        assertEquals("{}", Files.readString(mine.resolve("prov_b.json")));
    }
}
