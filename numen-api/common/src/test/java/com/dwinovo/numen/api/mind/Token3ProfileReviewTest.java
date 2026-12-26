package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.store.Atomic;
import com.dwinovo.numen.api.store.StoreException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class Token3ProfileReviewTest {

    private static final ModelCatalog CATALOG = new ModelCatalog(() -> null);

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String sha256(String text) {
        return sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertNoSecret(String text, String secret) {
        assertNotNull(text);
        assertFalse(text.contains(secret), "secret plaintext leaked");
        assertFalse(text.contains(sha256(secret)), "secret SHA-256 hash leaked");
        if (secret.length() >= 8) {
            int mid = secret.length() / 2;
            assertFalse(text.contains(secret.substring(0, mid)), "secret prefix leaked");
            assertFalse(text.contains(secret.substring(mid)), "secret suffix leaked");
        }
    }

    private static Map<String, String> snapshotTree(Path dir) throws IOException {
        Map<String, String> map = new TreeMap<>();
        if (!Files.exists(dir)) {
            return map;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted().toList()) {
                String rel = dir.relativize(p).toString();
                if (Files.isDirectory(p)) {
                    map.put(rel + "/", "DIR");
                } else {
                    map.put(rel, sha256(Files.readAllBytes(p)));
                }
            }
        }
        return map;
    }

    private static Path writeProfile(Path client, String id, String json) throws IOException {
        Path file = client.resolve("library/provider/my/" + id + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return file;
    }

    private static Path writeKey(Path client, String service, String value) throws IOException {
        Path file = client.resolve("keys/" + service + ".key");
        Files.createDirectories(file.getParent());
        Files.writeString(file, value, StandardCharsets.UTF_8);
        return file;
    }

    private static void writeMarker(Path client, String value) throws IOException {
        Files.createDirectories(client);
        Files.writeString(client.resolve(".token3-profiles-imported"), value, StandardCharsets.UTF_8);
    }

    private static void writeLegacy(Path root, String entriesJson) throws IOException {
        Files.writeString(root.resolve("providers.json"), "{\"entries\":[" + entriesJson + "]}", StandardCharsets.UTF_8);
    }

    private static Path writeOldBinding(Path root, String uuid, String content) throws IOException {
        Path file = root.resolve("companions").resolve(uuid).resolve(Bindings.FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Path writeNewBinding(Path client, String uuid, String content) throws IOException {
        Path file = client.resolve("companions").resolve(uuid).resolve(Bindings.FILE);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    private static Token3ProfileReview.ReviewItem itemOf(Token3ProfileReview.ReviewPlan plan, String id) {
        return plan.items().stream()
                .filter(i -> i.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing review item: " + id));
    }

    // ---- 1. Parity with Token3Profiles.migrate for all 15 presets and 9 aliases ----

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
    void matchesToken3ProfilesMigrateForAll15Presets(String oldProvider, String service, String model, String fullUrl,
                                                    @TempDir Path root) throws Exception {
        String secret = "sk-preset-secret-12345678";
        writeLegacy(root, """
                {"id":"prov_a","provider":"%s","model":"%s","base_url":"  ","api_key":"%s"}
                """.formatted(oldProvider, model, secret));
        Path client = root.resolve("client");
        Token3Profiles.migrate(client, CATALOG);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.TOKEN4_MARKER_2, plan.state());
        var item = itemOf(plan, "prov_a");
        assertEquals(Token3ProfileReview.Action.NO_OP, item.recommendation());
        assertFalse(item.canApply());
        assertTrue(item.drifts().isEmpty());
        assertEquals(service, item.expected().provider());
        assertEquals(fullUrl, item.expected().fullUrl());
        assertEquals(item.expected(), item.current());
        assertEquals(Token3ProfileReview.KeyMatch.MATCHES_LEGACY, item.keyStatus().targetMatch());
        assertNoSecret(plan.toString(), secret);
    }

    @ParameterizedTest
    @CsvSource({
            "KiMi, moonshotai",
            "doubao, volcengine",
            "ark, volcengine",
            "qwen, alibaba-cn",
            "tongyi, alibaba-cn",
            "aliyun, alibaba-cn",
            "glm, zhipuai",
            "SILICON, siliconflow-cn",
            "openai-compatible, openai"
    })
    void matchesToken3ProfilesMigrateForAll9Aliases(String alias, String service, @TempDir Path root) throws Exception {
        String secret = "sk-alias-secret-87654321";
        writeLegacy(root, """
                {"id":"prov_a","provider":"%s","model":"m","api_key":"%s"}
                """.formatted(alias, secret));
        Path client = root.resolve("client");
        Token3Profiles.migrate(client, CATALOG);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var item = itemOf(plan, "prov_a");
        assertEquals(Token3ProfileReview.Action.NO_OP, item.recommendation());
        assertFalse(item.canApply());
        assertEquals(service, item.expected().provider());
        assertEquals(service, item.current().provider());
        assertNoSecret(plan.toString(), secret);
    }

    // ---- 2. All ImportState values & read-only guarantee ----

    @Test
    void detectsAllImportStatesAndRejectsNonApplicableStates(@TempDir Path root) throws Exception {
        String secret = "sk-state-secret-99887766";
        Path client = root.resolve("client");

        // NO_LEGACY_FILE
        var noLegacy = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.NO_LEGACY_FILE, noLegacy.state());
        assertFalse(Files.exists(client), "preview must not create client directory");
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE,
                Token3ProfileReview.apply(client, CATALOG, noLegacy, Set.of()).status());

        // FIRST_TIME_PENDING
        writeLegacy(root, """
                {"id":"prov_a","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"}
                """.formatted(secret));
        var firstPending = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.FIRST_TIME_PENDING, firstPending.state());
        assertFalse(Files.exists(client), "preview must stay strictly read-only");
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE,
                Token3ProfileReview.apply(client, CATALOG, firstPending, Set.of("prov_a")).status());
        assertNoSecret(firstPending.toString(), secret);

        // LEGACY_MARKER_1
        writeMarker(client, "1");
        var marker1 = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.LEGACY_MARKER_1, marker1.state());
        assertNoSecret(marker1.toString(), secret);

        // TOKEN4_MARKER_2
        writeMarker(client, "2");
        var marker2 = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.TOKEN4_MARKER_2, marker2.state());
        assertNoSecret(marker2.toString(), secret);

        // UNKNOWN_MARKER
        writeMarker(client, "99");
        var unknownMarker = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.UNKNOWN_MARKER, unknownMarker.state());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE,
                Token3ProfileReview.apply(client, CATALOG, unknownMarker, Set.of("prov_a")).status());

        // UNREADABLE_MARKER (directory placeholder)
        Files.delete(client.resolve(".token3-profiles-imported"));
        Files.createDirectory(client.resolve(".token3-profiles-imported"));
        var badMarker = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.UNREADABLE_MARKER, badMarker.state());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE,
                Token3ProfileReview.apply(client, CATALOG, badMarker, Set.of("prov_a")).status());

        // UNREADABLE_LEGACY (malformed JSON containing secret)
        Files.delete(client.resolve(".token3-profiles-imported"));
        writeMarker(client, "1");
        Files.writeString(root.resolve("providers.json"), "{broken:" + secret, StandardCharsets.UTF_8);
        var badLegacy = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.UNREADABLE_LEGACY, badLegacy.state());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE,
                Token3ProfileReview.apply(client, CATALOG, badLegacy, Set.of("prov_a")).status());
        assertNoSecret(badLegacy.toString(), secret);

        // UNREADABLE_LEGACY (missing entries array)
        Files.writeString(root.resolve("providers.json"), "{\"wrong\":true}", StandardCharsets.UTF_8);
        assertEquals(Token3ProfileReview.ImportState.UNREADABLE_LEGACY,
                Token3ProfileReview.preview(client, CATALOG).state());
    }

    @Test
    void previewPerformsZeroDiskWrites(@TempDir Path root) throws Exception {
        String secret = "sk-readonly-secret-55443322";
        Path client = root.resolve("client");
        writeLegacy(root, """
                {"id":"prov_a","provider":"siliconflow","model":"m","api_key":"%s"}
                """.formatted(secret));
        writeMarker(client, "1");
        writeProfile(client, "prov_a", "{\"provider\":\"siliconflow\",\"protocol\":\"chat\",\"model\":\"m\",\"name\":\"SF\"}");
        writeKey(client, "siliconflow-cn", secret);
        Map<String, String> before = snapshotTree(root);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        Map<String, String> after = snapshotTree(root);
        assertEquals(before, after);
        assertNoSecret(plan.toString(), secret);
    }

    // ---- 3. Drift detection & targeted fixes preserving extension fields ----

    @Test
    void detectsAndFixesSiliconFlowDeepSeekMiniMaxLocalhostOpenAiAndEmptyCatalog(@TempDir Path root) throws Exception {
        String sfSecret = "sk-sf-secret-11111111";
        String dsSecret = "sk-ds-secret-22222222";
        String mmSecret = "sk-mm-secret-33333333";
        String lmSecret = "sk-lm-secret-44444444";
        String olSecret = "sk-ol-secret-55555555";
        String oaSecret = "sk-oa-secret-66666666";

        writeLegacy(root, """
                {"id":"prov_sf","provider":"siliconflow","model":"deepseek-ai/DeepSeek-V4-Pro","api_key":"%s"},
                {"id":"prov_ds","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"},
                {"id":"prov_mm","provider":"minimax","model":"MiniMax-M3","api_key":"%s"},
                {"id":"prov_lm","provider":"lmstudio","model":"local-m","api_key":"%s"},
                {"id":"prov_ol","provider":"ollama","model":"llama3","api_key":"%s"},
                {"id":"prov_oa","provider":"openai","model":"gpt-5.5","api_key":"%s"}
                """.formatted(sfSecret, dsSecret, mmSecret, lmSecret, olSecret, oaSecret));

        Path client = root.resolve("client");
        writeMarker(client, "1");

        // SiliconFlow drifted to international site + extension fields to preserve
        writeProfile(client, "prov_sf", """
                {"provider":"siliconflow","protocol":"chat","model":"deepseek-ai/DeepSeek-V4-Pro",
                 "name":"My SF","thinking":"high","ctx":128000,"max_tokens":4096,"token_saver":2,"custom_ext":"keep"}
                """);
        // DeepSeek missing /beta
        writeProfile(client, "prov_ds", """
                {"provider":"deepseek","protocol":"chat","model":"deepseek-v4-pro","base_url":"https://api.deepseek.com","name":"DS"}
                """);
        // MiniMax drifted to /anthropic/v1 + anthropic
        writeProfile(client, "prov_mm", """
                {"provider":"minimax","model":"MiniMax-M3","name":"MM"}
                """);
        // LM Studio drifted to 127.0.0.1
        writeProfile(client, "prov_lm", """
                {"provider":"lmstudio","protocol":"chat","model":"local-m","name":"LM"}
                """);
        // Ollama empty base_url missing from catalog
        writeProfile(client, "prov_ol", """
                {"provider":"ollama","protocol":"chat","model":"llama3","name":"OL"}
                """);
        // OpenAI protocol drifted to responses (default from @ai-sdk/openai)
        writeProfile(client, "prov_oa", """
                {"provider":"openai","model":"gpt-5.5","name":"OA"}
                """);

        writeKey(client, "siliconflow-cn", sfSecret);
        writeKey(client, "deepseek", dsSecret);
        writeKey(client, "minimax", mmSecret);
        writeKey(client, "token3_prov_lm", lmSecret);
        writeKey(client, "token3_prov_ol", olSecret);
        writeKey(client, "openai", oaSecret);

        String legacySha = sha256(Files.readAllBytes(root.resolve("providers.json")));
        String markerSha = sha256(Files.readAllBytes(client.resolve(".token3-profiles-imported")));

        var plan = Token3ProfileReview.preview(client, CATALOG);
        assertEquals(Token3ProfileReview.ImportState.LEGACY_MARKER_1, plan.state());

        var sf = itemOf(plan, "prov_sf");
        assertTrue(sf.drifts().contains(Token3ProfileReview.DriftKind.SILICONFLOW_REGION_DRIFT));
        assertTrue(sf.canApply());
        assertEquals("siliconflow-cn", sf.expected().provider());
        assertEquals("https://api.siliconflow.cn/v1", sf.expected().baseUrl());

        var ds = itemOf(plan, "prov_ds");
        assertTrue(ds.drifts().contains(Token3ProfileReview.DriftKind.DEEPSEEK_MISSING_BETA));
        assertTrue(ds.canApply());

        var mm = itemOf(plan, "prov_mm");
        assertTrue(mm.drifts().contains(Token3ProfileReview.DriftKind.MINIMAX_PATH_ANOMALY));
        assertTrue(mm.drifts().contains(Token3ProfileReview.DriftKind.PROTOCOL_DRIFT));
        assertTrue(mm.canApply());

        var lm = itemOf(plan, "prov_lm");
        assertTrue(lm.drifts().contains(Token3ProfileReview.DriftKind.LOCALHOST_HOST_DRIFT));
        assertTrue(lm.canApply());

        var ol = itemOf(plan, "prov_ol");
        assertTrue(ol.drifts().contains(Token3ProfileReview.DriftKind.EMPTY_URL_MISSING_CATALOG));
        assertTrue(ol.canApply());

        var oa = itemOf(plan, "prov_oa");
        assertTrue(oa.drifts().contains(Token3ProfileReview.DriftKind.PROTOCOL_DRIFT));
        assertTrue(oa.canApply());

        for (String s : new String[]{sfSecret, dsSecret, mmSecret, lmSecret, olSecret, oaSecret}) {
            assertNoSecret(plan.toString(), s);
        }

        // Apply all 6
        var result = Token3ProfileReview.apply(client, CATALOG, plan,
                Set.of("prov_sf", "prov_ds", "prov_mm", "prov_lm", "prov_ol", "prov_oa"));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, result.status());
        assertEquals(6, result.appliedIds().size());
        for (String s : new String[]{sfSecret, dsSecret, mmSecret, lmSecret, olSecret, oaSecret}) {
            assertNoSecret(result.toString(), s);
        }

        // Verify SiliconFlow extension fields preserved verbatim
        JsonObject sfJson = JsonParser.parseString(
                Files.readString(client.resolve("library/provider/my/prov_sf.json"))).getAsJsonObject();
        assertEquals("siliconflow-cn", sfJson.get("provider").getAsString());
        assertEquals("https://api.siliconflow.cn/v1", sfJson.get("base_url").getAsString());
        assertEquals("My SF", sfJson.get("name").getAsString());
        assertEquals("high", sfJson.get("thinking").getAsString());
        assertEquals(128000, sfJson.get("ctx").getAsInt());
        assertEquals(4096, sfJson.get("max_tokens").getAsInt());
        assertEquals(2, sfJson.get("token_saver").getAsInt());
        assertEquals("keep", sfJson.get("custom_ext").getAsString());
        assertNotNull(ProviderLibrary.profileFromJson(sfJson));

        // Verify legacy file and marker were never touched
        assertEquals(legacySha, sha256(Files.readAllBytes(root.resolve("providers.json"))));
        assertEquals(markerSha, sha256(Files.readAllBytes(client.resolve(".token3-profiles-imported"))));

        // Idempotency checks
        var afterPlan = Token3ProfileReview.preview(client, CATALOG);
        for (var item : afterPlan.items()) {
            assertEquals(Token3ProfileReview.Action.NO_OP, item.recommendation());
            assertFalse(item.canApply());
        }
        assertEquals(Token3ProfileReview.ApplyStatus.STALE_PLAN,
                Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_sf")).status());

        Map<String, String> beforeNoOp = snapshotTree(client);
        var noOpResult = Token3ProfileReview.apply(client, CATALOG, afterPlan, Set.of("prov_sf"));
        assertEquals(Token3ProfileReview.ApplyStatus.NO_OP, noOpResult.status());
        assertEquals(beforeNoOp, snapshotTree(client));
    }

    @ParameterizedTest
    @CsvSource({
            "KiMi, moonshotai, https://api.moonshot.ai/v1",
            "doubao, volcengine, https://ark.cn-beijing.volces.com/api/v3",
            "ark, volcengine, https://ark.cn-beijing.volces.com/api/v3",
            "qwen, alibaba-cn, https://dashscope.aliyuncs.com/compatible-mode/v1",
            "tongyi, alibaba-cn, https://dashscope.aliyuncs.com/compatible-mode/v1",
            "aliyun, alibaba-cn, https://dashscope.aliyuncs.com/compatible-mode/v1",
            "glm, zhipuai, https://open.bigmodel.cn/api/paas/v4",
            "SILICON, siliconflow-cn, https://api.siliconflow.cn/v1",
            "openai-compatible, openai, https://api.openai.com/v1"
    })
    void detectsAll9LegacyAliasesInCurrentProfile(String alias, String targetService, String targetUrl,
                                                  @TempDir Path root) throws Exception {
        String secret = "sk-cur-alias-secret-424242";
        writeLegacy(root, """
                {"id":"prov_a","provider":"%s","model":"m","api_key":"%s"}
                """.formatted(alias, secret));
        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeProfile(client, "prov_a", """
                {"provider":"%s","protocol":"chat","model":"m","name":"Alias"}
                """.formatted(alias));
        writeKey(client, targetService, secret);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var item = itemOf(plan, "prov_a");
        assertTrue(item.drifts().contains(Token3ProfileReview.DriftKind.LEGACY_ALIAS_DRIFT));
        assertEquals(Token3ProfileReview.Action.FIX_PROFILE, item.recommendation());
        assertTrue(item.canApply());
        assertEquals(targetService, item.expected().provider());
        assertEquals(targetUrl, item.expected().baseUrl());
        assertNoSecret(plan.toString(), secret);

        var res = Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_a"));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, res.status());
        assertEquals(Token3ProfileReview.Action.NO_OP,
                itemOf(Token3ProfileReview.preview(client, CATALOG), "prov_a").recommendation());
    }

    @Test
    void respectsExplicitSiliconFlowInternationalOverride(@TempDir Path root) throws Exception {
        String secret = "sk-sf-intl-secret-909090";
        writeLegacy(root, """
                {"id":"prov_intl","provider":"siliconflow","model":"m","base_url":"https://api.siliconflow.com/v1","api_key":"%s"}
                """.formatted(secret));
        Path client = root.resolve("client");
        writeMarker(client, "2");
        writeProfile(client, "prov_intl", """
                {"provider":"token3_prov_intl","protocol":"chat","model":"m","base_url":"https://api.siliconflow.com/v1","name":"Global SF"}
                """);
        writeKey(client, "token3_prov_intl", secret);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var item = itemOf(plan, "prov_intl");
        assertFalse(item.drifts().contains(Token3ProfileReview.DriftKind.SILICONFLOW_REGION_DRIFT));
        assertEquals(Token3ProfileReview.Action.NO_OP, item.recommendation());
        assertNoSecret(plan.toString(), secret);
    }

    // ---- 4. Conflicts, deleted profiles, bindings, unsafe URLs ----

    @Test
    void blocksDuplicateIdsKeyConflictsCrossNamespaceAndInvalidIds(@TempDir Path root) throws Exception {
        String keyA = "sk-conflict-alpha-111111";
        String keyB = "sk-conflict-beta-222222";
        String otherKey = "sk-other-ns-secret-333333";
        String dsKey = "sk-deepseek-legacy-444444";
        String dsExisting = "sk-deepseek-existing-555555";

        writeLegacy(root, """
                {"id":"prov_dup","provider":"openai","model":"a","api_key":"%s"},
                {"id":"prov_DUP","provider":"deepseek","model":"b","api_key":"%s"},
                {"id":"prov_sf1","provider":"siliconflow","model":"m1","api_key":"%s"},
                {"id":"prov_sf2","provider":"silicon","model":"m2","api_key":"%s"},
                {"id":"prov_ns","provider":"openai","model":"gpt-5.5","api_key":"%s"},
                {"id":"prov_ds","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"},
                {"id":"../../bad","provider":"openai","model":"x","api_key":"%s"}
                """.formatted(keyA, keyB, keyA, keyB, otherKey, dsKey, keyA));

        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeProfile(client, "prov_dup", "{\"provider\":\"openai\",\"protocol\":\"chat\",\"model\":\"a\"}");
        writeProfile(client, "prov_sf1", "{\"provider\":\"siliconflow\",\"protocol\":\"chat\",\"model\":\"m1\"}");
        writeProfile(client, "prov_sf2", "{\"provider\":\"silicon\",\"protocol\":\"chat\",\"model\":\"m2\"}");
        writeProfile(client, "prov_ns", "{\"provider\":\"openai\",\"model\":\"gpt-5.5\"}");
        writeProfile(client, "prov_ds", "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\"}");

        // Another namespace occupies openai
        Path other = client.resolve("library/provider/other/manual.json");
        Files.createDirectories(other.getParent());
        Files.writeString(other, "{\"provider\":\"openai\",\"model\":\"other\",\"base_url\":\"https://example.org/v1\"}");

        // Existing deepseek key differs from legacy
        writeKey(client, "deepseek", dsExisting);

        var plan = Token3ProfileReview.preview(client, CATALOG);

        var dup = itemOf(plan, "prov_dup");
        assertEquals(Token3ProfileReview.Action.SKIP_CONFLICT, dup.recommendation());
        assertFalse(dup.canApply());
        assertTrue(dup.drifts().contains(Token3ProfileReview.DriftKind.CONFLICT_PROFILE));

        var sf1 = itemOf(plan, "prov_sf1");
        var sf2 = itemOf(plan, "prov_sf2");
        assertEquals(Token3ProfileReview.Action.SKIP_CONFLICT, sf1.recommendation());
        assertEquals(Token3ProfileReview.Action.SKIP_CONFLICT, sf2.recommendation());
        assertEquals(Token3ProfileReview.KeySource.CONFLICT_WITH_OTHER_PROFILE, sf1.keyStatus().source());

        var ns = itemOf(plan, "prov_ns");
        assertEquals(Token3ProfileReview.Action.SKIP_CONFLICT, ns.recommendation());
        assertEquals("cross_namespace_service_conflict", ns.reasonCode());

        var ds = itemOf(plan, "prov_ds");
        assertEquals(Token3ProfileReview.Action.SKIP_CONFLICT, ds.recommendation());
        assertEquals(Token3ProfileReview.KeyMatch.DIFFERS_FROM_LEGACY, ds.keyStatus().targetMatch());

        var bad = itemOf(plan, "../../bad");
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, bad.recommendation());
        assertFalse(bad.canApply());

        for (String s : new String[]{keyA, keyB, otherKey, dsKey, dsExisting}) {
            assertNoSecret(plan.toString(), s);
        }

        // Apply ignores every conflicted item and preserves existing key untouched
        var res = Token3ProfileReview.apply(client, CATALOG, plan,
                Set.of("prov_dup", "prov_sf1", "prov_sf2", "prov_ns", "prov_ds", "../../bad"));
        assertEquals(Token3ProfileReview.ApplyStatus.NO_OP, res.status());
        assertEquals(dsExisting, Files.readString(client.resolve("keys/deepseek.key")));
    }

    @Test
    void doesNotResurrectDeletedProfilesOrOverwriteUserOrCorruptedBindings(@TempDir Path root) throws Exception {
        String secret = "sk-bind-secret-77788899";
        String whoDeleted = UUID.randomUUID().toString();
        String whoOverride = UUID.randomUUID().toString();
        String whoCorrupted = UUID.randomUUID().toString();

        writeLegacy(root, """
                {"id":"prov_del","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"},
                {"id":"prov_ovr","provider":"siliconflow","model":"m","api_key":"%s"},
                {"id":"prov_cor","provider":"deepseek","model":"m","api_key":"%s"}
                """.formatted(secret, secret, secret));

        writeOldBinding(root, whoDeleted, "{\"provider\":\"prov_del\"}");
        writeOldBinding(root, whoOverride, "{\"provider\":\"prov_ovr\"}");
        writeOldBinding(root, whoCorrupted, "{\"provider\":\"prov_cor\"}");

        Path client = root.resolve("client");
        writeMarker(client, "2");
        writeNewBinding(client, whoDeleted, "{\"v\":2,\"provider\":\"my:prov_del\"}");
        writeNewBinding(client, whoOverride, "{\"provider\":\"my:manual\"}");
        writeNewBinding(client, whoCorrupted, "{corrupted-json");

        // prov_del intentionally deleted from my/
        writeProfile(client, "prov_ovr", "{\"provider\":\"siliconflow\",\"protocol\":\"chat\",\"model\":\"m\"}");
        writeProfile(client, "prov_cor", "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"m\",\"base_url\":\"https://api.deepseek.com\"}");

        var plan = Token3ProfileReview.preview(client, CATALOG);

        var del = itemOf(plan, "prov_del");
        assertEquals(Token3ProfileReview.Action.SKIP_MISSING_OR_DELETED, del.recommendation());
        assertFalse(del.canApply());
        assertTrue(del.drifts().contains(Token3ProfileReview.DriftKind.USER_DELETED_OR_MISSING_PROFILE));
        assertTrue(del.drifts().contains(Token3ProfileReview.DriftKind.BINDING_ANOMALY));

        var ovr = itemOf(plan, "prov_ovr");
        assertTrue(ovr.bindings().stream().anyMatch(b -> "USER_OVERRIDDEN".equals(b.status())));

        var cor = itemOf(plan, "prov_cor");
        assertTrue(cor.bindings().stream().anyMatch(b -> "NEW_BINDING_CORRUPTED".equals(b.status())));

        var res = Token3ProfileReview.apply(client, CATALOG, plan,
                Set.of("prov_del", "prov_ovr", "prov_cor"),
                new Token3ProfileReview.ApplyOptions(false, true));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, res.status());
        assertFalse(Files.exists(client.resolve("library/provider/my/prov_del.json")));
        assertEquals("{\"provider\":\"my:manual\"}",
                Files.readString(client.resolve("companions").resolve(whoOverride).resolve(Bindings.FILE)));
        assertEquals("{corrupted-json",
                Files.readString(client.resolve("companions").resolve(whoCorrupted).resolve(Bindings.FILE)));
        assertNoSecret(plan.toString(), secret);
        assertNoSecret(res.toString(), secret);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"base_url\":{}",
            "\"base_url\":\"https://user@example.org/v1\"",
            "\"base_url\":\"relative/path\"",
            "\"base_url\":\"http://example.org/v1\"",
            "\"base_url\":\"https://example.org/v1?key=sk-query-secret-999999\"",
            "\"protocol\":\"unrecognized\"",
            "\"protocol\":\"responses\""
    })
    void marksUnsafeOrAmbiguousLegacyRoutesNonApplicableWithoutLeakingQuery(String field, @TempDir Path root)
            throws Exception {
        String querySecret = "sk-query-secret-999999";
        String apiSecret = "sk-api-secret-888888";
        writeLegacy(root, """
                {"id":"prov_a","provider":"openai","model":"m","api_key":"%s",%s}
                """.formatted(apiSecret, field));
        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeProfile(client, "prov_a", "{\"provider\":\"token3_prov_a\",\"protocol\":\"chat\",\"model\":\"m\"}");

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var item = itemOf(plan, "prov_a");
        assertFalse(item.canApply());
        assertTrue(item.recommendation() == Token3ProfileReview.Action.SKIP_UNSAFE
                || item.recommendation() == Token3ProfileReview.Action.MANUAL_ONLY);
        assertNoSecret(plan.toString(), querySecret);
        assertNoSecret(plan.toString(), apiSecret);
    }

    // ---- 5. Optional create-only flags ----

    @Test
    void allowCreateOptionsCreateMissingKeyAndBindingWithoutOverwritingExisting(@TempDir Path root) throws Exception {
        String secret = "sk-create-opt-secret-123123";
        String who = UUID.randomUUID().toString();
        writeLegacy(root, """
                {"id":"prov_a","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"}
                """.formatted(secret));
        writeOldBinding(root, who, "{\"provider\":\"prov_a\"}");

        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeProfile(client, "prov_a", "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\"}");

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var res = Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_a"),
                new Token3ProfileReview.ApplyOptions(true, true));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, res.status());
        assertEquals(secret, Files.readString(client.resolve("keys/deepseek.key")));
        Path newBinding = client.resolve("companions").resolve(who).resolve(Bindings.FILE);
        assertTrue(Files.isRegularFile(newBinding));
        assertTrue(Files.readString(newBinding).contains("my:prov_a"));
        assertNoSecret(plan.toString(), secret);
        assertNoSecret(res.toString(), secret);
    }

    // ---- 6. Atomic rollback drills ----

    @Test
    void rollsBackWrittenFilesWhenWriteHookFailsMidway(@TempDir Path root) throws Exception {
        String sfSecret = "sk-rb-sf-secret-123456";
        String dsSecret = "sk-rb-ds-secret-654321";
        writeLegacy(root, """
                {"id":"prov_a","provider":"siliconflow","model":"m","api_key":"%s"},
                {"id":"prov_b","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"}
                """.formatted(sfSecret, dsSecret));
        Path client = root.resolve("client");
        writeMarker(client, "1");
        Path fileA = writeProfile(client, "prov_a",
                "{\"provider\":\"siliconflow\",\"protocol\":\"chat\",\"model\":\"m\",\"name\":\"A\"}");
        Path fileB = writeProfile(client, "prov_b",
                "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\",\"name\":\"B\"}");

        byte[] origA = Files.readAllBytes(fileA);
        byte[] origB = Files.readAllBytes(fileB);
        String shaA = sha256(origA);
        String shaB = sha256(origB);

        var plan = Token3ProfileReview.preview(client, CATALOG);
        AtomicInteger calls = new AtomicInteger();
        Token3ProfileReview.writer = (path, bytes) -> {
            if (calls.incrementAndGet() == 3) {
                throw new StoreException("simulated write failure on third file");
            }
            Atomic.write(path, bytes);
        };
        try {
            var res = Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_a", "prov_b"),
                    new Token3ProfileReview.ApplyOptions(true, false));
            assertEquals(Token3ProfileReview.ApplyStatus.ROLLED_BACK, res.status());
            assertTrue(res.appliedIds().isEmpty());
            assertTrue(res.rollbackErrors().isEmpty());
            assertNoSecret(res.toString(), sfSecret);
            assertNoSecret(res.toString(), dsSecret);
        } finally {
            Token3ProfileReview.writer = Atomic::write;
        }

        assertArrayEquals(origA, Files.readAllBytes(fileA));
        assertArrayEquals(origB, Files.readAllBytes(fileB));
        assertEquals(shaA, sha256(Files.readAllBytes(fileA)));
        assertEquals(shaB, sha256(Files.readAllBytes(fileB)));
        assertFalse(Files.exists(client.resolve("keys/siliconflow-cn.key")));
        assertFalse(Files.exists(client.resolve("keys/deepseek.key")));
    }

    @Test
    void rollsBackWhenTmpDirectoryCollisionFailsAtomicWrite(@TempDir Path root) throws Exception {
        String sfSecret = "sk-dir-sf-secret-112233";
        String dsSecret = "sk-dir-ds-secret-445566";
        writeLegacy(root, """
                {"id":"prov_a","provider":"siliconflow","model":"m","api_key":"%s"},
                {"id":"prov_b","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"}
                """.formatted(sfSecret, dsSecret));
        Path client = root.resolve("client");
        writeMarker(client, "1");
        Path fileA = writeProfile(client, "prov_a",
                "{\"provider\":\"siliconflow\",\"protocol\":\"chat\",\"model\":\"m\",\"name\":\"A\"}");
        Path fileB = writeProfile(client, "prov_b",
                "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\",\"name\":\"B\"}");
        writeKey(client, "siliconflow-cn", sfSecret);
        writeKey(client, "deepseek", dsSecret);

        byte[] origA = Files.readAllBytes(fileA);
        byte[] origB = Files.readAllBytes(fileB);
        String shaA = sha256(origA);
        String shaB = sha256(origB);

        // Snapshot plan first, then block prov_b.json.tmp with a directory so Atomic.write fails midway
        var plan = Token3ProfileReview.preview(client, CATALOG);
        Path tmpB = fileB.resolveSibling(fileB.getFileName() + ".tmp");
        Files.createDirectory(tmpB);

        var res = Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_a", "prov_b"));
        assertEquals(Token3ProfileReview.ApplyStatus.ROLLED_BACK, res.status());
        assertTrue(res.appliedIds().isEmpty());
        assertTrue(res.rollbackErrors().isEmpty());

        assertArrayEquals(origA, Files.readAllBytes(fileA));
        assertArrayEquals(origB, Files.readAllBytes(fileB));
        assertEquals(shaA, sha256(Files.readAllBytes(fileA)));
        assertEquals(shaB, sha256(Files.readAllBytes(fileB)));
        assertNoSecret(res.toString(), sfSecret);
        assertNoSecret(res.toString(), dsSecret);
    }

    // ---- 7. Invalid ID sanitization & symlink escape protection ----

    @Test
    void sanitizesControlCharsNonAsciiOversizedAndCollidingInvalidIds(@TempDir Path root) throws Exception {
        String secret = "sk-badid-secret-121212";
        String oversized = "z".repeat(200);
        writeLegacy(root, """
                {"id":"prov_ok","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"},
                {"id":"","provider":"openai","model":"m","api_key":"%s"},
                {"id":"\\r\\n\\t\\u0000\\u202E","provider":"openai","model":"m","api_key":"%s"},
                {"id":"bad\\nid\\r\\t\\u0000\\u001b[31m","provider":"openai","model":"m","api_key":"%s"},
                {"id":"bad id\\u4e2d","provider":"openai","model":"m","api_key":"%s"},
                {"id":"%s","provider":"openai","model":"m","api_key":"%s"},
                {"id":"prov_ok\\n","provider":"openai","model":"m","api_key":"%s"}
                """.formatted(secret, secret, secret, secret, secret, oversized, secret, secret));

        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeProfile(client, "prov_ok",
                "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\"}");
        writeKey(client, "deepseek", secret);

        var plan = Token3ProfileReview.preview(client, CATALOG);

        var valid = itemOf(plan, "prov_ok");
        assertEquals(Token3ProfileReview.Action.FIX_PROFILE, valid.recommendation());
        assertTrue(valid.canApply());

        var empty = itemOf(plan, "invalid_empty_id");
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, empty.recommendation());

        var strippedCtrl = itemOf(plan, "badid[31m");
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, strippedCtrl.recommendation());

        var sanitizedSpace = itemOf(plan, "bad_id_");
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, sanitizedSpace.recommendation());

        var colliding = itemOf(plan, "invalid_prov_ok");
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, colliding.recommendation());

        var longItem = plan.items().stream()
                .filter(i -> i.id().startsWith("zzz") && i.id().endsWith("..."))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing truncated invalid id item"));
        assertTrue(longItem.id().length() <= 95);
        assertEquals(Token3ProfileReview.Action.SKIP_UNSAFE, longItem.recommendation());

        for (var item : plan.items()) {
            for (int i = 0; i < item.id().length(); i++) {
                int cp = item.id().codePointAt(i);
                assertFalse(Character.isISOControl(cp), "control char leaked in id: " + item.id());
                assertNotEquals(Character.FORMAT, Character.getType(cp), "format char leaked in id: " + item.id());
            }
        }
        assertNoSecret(plan.toString(), secret);
    }

    @Test
    void rejectsSymlinkEscapeWriteTargets(@TempDir Path root) throws Exception {
        String secret = "sk-symlink-secret-343434";
        writeLegacy(root, """
                {"id":"prov_sym","provider":"deepseek","model":"deepseek-v4-pro","api_key":"%s"}
                """.formatted(secret));
        Path client = root.resolve("client");
        writeMarker(client, "1");

        Path outsideDir = root.resolve("outside");
        Files.createDirectories(outsideDir);
        Path outsideProfile = outsideDir.resolve("target.json");
        String originalProfile = "{\"provider\":\"deepseek\",\"protocol\":\"chat\",\"model\":\"deepseek-v4-pro\",\"base_url\":\"https://api.deepseek.com\",\"name\":\"Outside\"}";
        Files.writeString(outsideProfile, originalProfile, StandardCharsets.UTF_8);

        Path myDir = client.resolve("library/provider/my");
        Files.createDirectories(myDir);
        Path linkProfile = myDir.resolve("prov_sym.json");
        try {
            Files.createSymbolicLink(linkProfile, outsideProfile);
        } catch (UnsupportedOperationException | IOException ex) {
            Assumptions.assumeTrue(false, "OS/environment does not permit creating symlinks: " + ex.getMessage());
            return;
        }

        var plan = Token3ProfileReview.preview(client, CATALOG);
        var res = Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_sym"));
        assertEquals(Token3ProfileReview.ApplyStatus.NO_OP, res.status());
        assertEquals("unsafe_write_target", res.skippedReasons().get("prov_sym"));
        assertEquals(originalProfile, Files.readString(outsideProfile, StandardCharsets.UTF_8));

        // Also test a non-existent key leaf under a symlinked keys directory pointing outside clientRoot.
        Files.delete(linkProfile);
        writeProfile(client, "prov_sym", originalProfile);
        Path outsideKeys = outsideDir.resolve("keys");
        Files.createDirectories(outsideKeys);
        Path linkKeys = client.resolve("keys");
        try {
            Files.createSymbolicLink(linkKeys, outsideKeys);
        } catch (UnsupportedOperationException | IOException ex) {
            Assumptions.assumeTrue(false, "OS/environment does not permit creating dir symlinks: " + ex.getMessage());
            return;
        }

        var keyPlan = Token3ProfileReview.preview(client, CATALOG);
        var keyRes = Token3ProfileReview.apply(client, CATALOG, keyPlan, Set.of("prov_sym"),
                new Token3ProfileReview.ApplyOptions(true, false));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, keyRes.status());
        assertFalse(Files.exists(outsideKeys.resolve("deepseek.key")),
                "must not create key file through symlink escaping clientRoot");
        assertNoSecret(keyRes.toString(), secret);
    }

    @Test
    void selectedProfileIsReadOnlyUntilConfirmedAndPinsTheLegacyRoute(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeLegacy(root, """
                {"id":"prov_demo","provider":"deepseek","model":"m","api_key":"fixture-a"},
                {"id":"prov_other","provider":"deepseek","model":"m","api_key":"fixture-a"}
                """);
        String old = """
                {"provider":"deepseek","protocol":"chat","model":"m","base_url":"https://api.deepseek.com","custom":"keep"}
                """;
        Path file = writeProfile(client, "prov_demo", old);
        writeProfile(client, "prov_other", old);
        writeKey(client, "deepseek", "fixture-a");
        Map<String, String> before = snapshotTree(root);
        var check = ProfileRouteCheck.inspect(client, CATALOG, "my:prov_demo");
        assertEquals(ProfileRouteCheck.Status.READY, check.status());
        assertTrue(check.expected().endsWith("/beta"));
        assertFalse(check.current().contains("fixture-a"));
        assertEquals(before, snapshotTree(root));
        assertEquals(Token3ProfileReview.ApplyStatus.APPLIED, check.confirm(client, CATALOG));
        var result = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertEquals("https://api.deepseek.com/beta", result.get("base_url").getAsString());
        assertEquals("chat", result.get("protocol").getAsString());
        assertEquals("keep", result.get("custom").getAsString());
        var after = snapshotTree(root);
        String entry = root.relativize(file).toString();
        assertNotEquals(before.remove(entry), after.remove(entry));
        assertEquals(before, after);
        assertEquals(ProfileRouteCheck.Status.MATCH, ProfileRouteCheck.inspect(client, CATALOG, "my:prov_demo").status());
        assertEquals(Token3ProfileReview.ApplyStatus.STALE_PLAN, check.confirm(client, CATALOG));
    }

    @Test
    void selectedProfileRejectsEditsBetweenPreviewAndConfirmation(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        writeMarker(client, "2");
        writeLegacy(root, """
                {"id":"prov_a","provider":"siliconflow","model":"m","api_key":"fixture-a"}
                """);
        writeProfile(client, "prov_a", """
                {"provider":"siliconflow","protocol":"chat","model":"m"}
                """);
        writeKey(client, "siliconflow-cn", "fixture-a");
        var check = ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a");
        assertEquals(ProfileRouteCheck.Status.READY, check.status());
        assertTrue(check.expected().contains("api.siliconflow.cn"));
        writeKey(client, "siliconflow-cn", "changed");
        var before = snapshotTree(root);
        assertEquals(Token3ProfileReview.ApplyStatus.STALE_PLAN, check.confirm(client, CATALOG));
        assertEquals(before, snapshotTree(root));
        var conflict = ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a");
        assertEquals(ProfileRouteCheck.Status.CHECK_KEY, conflict.status());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE, conflict.confirm(client, CATALOG));
    }

    @Test
    void keylessDraftCannotAdoptAnExistingIsolatedKey(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        writeMarker(client, "1");
        writeLegacy(root, """
                {"id":"prov_a","provider":"deepseek","model":"m"}
                """);
        writeProfile(client, "prov_a", """
                {"provider":"deepseek","model":"m","base_url":"https://api.deepseek.com"}
                """);
        writeKey(client, "token3_prov_a", "belongs-to-other-profile");
        var before = snapshotTree(root);
        var plan = Token3ProfileReview.preview(client, CATALOG);
        assertFalse(itemOf(plan, "prov_a").canApply());
        assertEquals(Token3ProfileReview.ApplyStatus.NO_OP,
                Token3ProfileReview.apply(client, CATALOG, plan, Set.of("prov_a")).status());
        assertEquals(before, snapshotTree(root));
    }

    @ParameterizedTest
    @ValueSource(strings = {"other:prov_a", "my:normal", "my:prov_../x", "prov_a", "my:prov_"})
    void oldRouteMenuIsLimitedToLocalImportedIds(String id) {
        assertFalse(ProfileRouteCheck.available(id));
    }

    @Test
    void userChangesAndCustomAddressesNeverBecomeOneClickRepairs(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        writeMarker(client, "2");
        writeLegacy(root, """
                {"id":"prov_a","provider":"deepseek","model":"m","api_key":"fixture-a"}
                """);
        writeKey(client, "deepseek", "fixture-a");
        writeProfile(client, "prov_a", """
                {"provider":"deepseek","model":"changed","base_url":"https://api.deepseek.com"}
                """);
        assertEquals(ProfileRouteCheck.Status.MANUAL, ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a").status());
        writeProfile(client, "prov_a", """
                {"provider":"deepseek","model":"m","base_url":"https://private.invalid/fixture-private-path"}
                """);
        var before = snapshotTree(root);
        var check = ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a");
        assertEquals(ProfileRouteCheck.Status.MANUAL, check.status());
        assertTrue(check.current().isEmpty());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE, check.confirm(client, CATALOG));
        assertEquals(before, snapshotTree(root));
    }

    @Test
    void missingKeyOrMarkerDoesNotAuthorizeAnyWrite(@TempDir Path root) throws Exception {
        Path client = root.resolve("client");
        writeLegacy(root, """
                {"id":"prov_a","provider":"deepseek","model":"m","api_key":"fixture-a"}
                """);
        writeProfile(client, "prov_a", """
                {"provider":"deepseek","protocol":"chat","model":"m","base_url":"https://api.deepseek.com"}
                """);
        assertEquals(ProfileRouteCheck.Status.MANUAL, ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a").status());
        writeMarker(client, "2");
        var before = snapshotTree(root);
        var check = ProfileRouteCheck.inspect(client, CATALOG, "my:prov_a");
        assertEquals(ProfileRouteCheck.Status.CHECK_KEY, check.status());
        assertEquals(Token3ProfileReview.ApplyStatus.REJECTED_STATE, check.confirm(client, CATALOG));
        assertEquals(before, snapshotTree(root));
    }
}
