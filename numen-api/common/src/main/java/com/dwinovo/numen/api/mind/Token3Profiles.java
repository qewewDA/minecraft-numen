package com.dwinovo.numen.api.mind;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.agent.llm.ModelCatalog;
import com.dwinovo.numen.api.agent.llm.ProviderLibrary;
import com.dwinovo.numen.api.library.EntryId;
import com.dwinovo.numen.api.store.Atomic;
import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.api.store.JsonDoc;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** 客户端首次读取旧档。新目录已有的文件归用户，不合并或覆盖。 */
final class Token3Profiles {
    private Token3Profiles() {}

    /** token3 内置 numen_providers.json 的发送地址和协议。service 仅用于匹配新目录，空值表示独立的本机服务。 */
    record LegacyProvider(String service, String baseUrl, String protocol) {}

    private static final Map<String, LegacyProvider> LEGACY = Map.ofEntries(
            Map.entry("openai", new LegacyProvider("openai", "https://api.openai.com/v1", "chat")),
            Map.entry("anthropic", new LegacyProvider("anthropic", "https://api.anthropic.com/v1", "anthropic")),
            Map.entry("deepseek", new LegacyProvider("deepseek", "https://api.deepseek.com/beta", "chat")),
            Map.entry("moonshot", new LegacyProvider("moonshotai", "https://api.moonshot.ai/v1", "chat")),
            Map.entry("zhipu", new LegacyProvider("zhipuai", "https://open.bigmodel.cn/api/paas/v4", "chat")),
            Map.entry("siliconflow", new LegacyProvider("siliconflow-cn", "https://api.siliconflow.cn/v1", "chat")),
            Map.entry("minimax", new LegacyProvider("minimax", "https://api.minimax.io/v1", "chat")),
            Map.entry("volcengine", new LegacyProvider("volcengine", "https://ark.cn-beijing.volces.com/api/v3", "chat")),
            Map.entry("dashscope", new LegacyProvider("alibaba-cn", "https://dashscope.aliyuncs.com/compatible-mode/v1", "chat")),
            Map.entry("openrouter", new LegacyProvider("openrouter", "https://openrouter.ai/api/v1", "chat")),
            Map.entry("gemini", new LegacyProvider("google", "https://generativelanguage.googleapis.com/v1beta/openai", "chat")),
            Map.entry("grok", new LegacyProvider("xai", "https://api.x.ai/v1", "chat")),
            Map.entry("ollama", new LegacyProvider(null, "http://localhost:11434/v1", "chat")),
            Map.entry("lmstudio", new LegacyProvider(null, "http://localhost:1234/v1", "chat")),
            Map.entry("vllm", new LegacyProvider(null, "http://localhost:8000/v1", "chat")));

    /** 与 token3 的 ProviderRegistry.canonicalId 一致。未知 id 不能按新版目录猜。 */
    static String canonicalLegacyId(String provider) {
        String id = provider.toLowerCase(Locale.ROOT);
        return switch (id) {
            case "kimi" -> "moonshot";
            case "doubao", "ark" -> "volcengine";
            case "qwen", "tongyi", "aliyun" -> "dashscope";
            case "glm" -> "zhipu";
            case "silicon" -> "siliconflow";
            case "openai-compatible" -> "openai";
            default -> id;
        };
    }

    static LegacyProvider preset(String provider) {
        return LEGACY.get(canonicalLegacyId(provider));
    }

    static boolean builtIn(String url) {
        return LEGACY.values().stream().anyMatch(p -> p.baseUrl().equals(url));
    }

    static void migrate(Path client, ModelCatalog catalog) {
        Path legacy = client.resolveSibling("providers.json");
        Path done = client.resolve(".token3-profiles-imported");
        if (!Files.isRegularFile(legacy)) return;
        try {
            if (Files.exists(done)) {
                if ("1".equals(Files.readString(done).strip())) {
                    Constants.LOG.warn("[numen-import] earlier token3 import detected; verify provider regions, URLs and protocols before use");
                }
                return;
            }
            var root = JsonParser.parseString(Files.readString(legacy)).getAsJsonObject();
            if (!(root.get("entries") instanceof JsonArray entries)) return;
            Path library = client.resolve("library").resolve(ProviderLibrary.KIND.dir());
            Path mine = library.resolve(EntryId.MINE);
            Path keyDir = client.resolve("keys");
            Set<String> existing = existingServices(library);
            Set<String> reserved = boundProfiles(client.resolve("companions"));
            Map<String, JsonObject> profiles = new HashMap<>();
            Map<String, String> keys = new HashMap<>();
            Set<String> conflicts = new HashSet<>();

            // 先看完整批，避免第一条写入后才发现同服务有两把不同的钥匙。
            for (var entry : uniqueEntries(entries).entrySet()) {
                String id = entry.getKey();
                if (reserved.contains(id) || Files.exists(mine.resolve(id + ".json"))) continue;
                JsonObject source = entry.getValue();
                try {
                    JsonObject profile = convert(id, source, catalog);
                    profiles.put(id, profile);
                    String service = text(profile, "provider");
                    if (service.isEmpty()) continue;
                    String secret = text(source, "api_key");
                    String first = keys.putIfAbsent(service, secret);
                    if (first != null && !first.equals(secret)) conflicts.add(service);
                } catch (RuntimeException malformed) {
                    Constants.LOG.warn("[numen-import] skipped an unreadable legacy profile");
                }
            }
            for (var entry : keys.entrySet()) {
                String service = entry.getKey();
                Path file = keyDir.resolve(service + ".key");
                if (Files.exists(file)) {
                    if (!Files.readString(file).strip().equals(entry.getValue())) conflicts.add(service);
                } else if (existing.contains(service)) conflicts.add(service);
            }

            Set<String> bindable = new HashSet<>();
            for (var entry : profiles.entrySet()) {
                String id = entry.getKey();
                JsonObject profile = entry.getValue();
                String service = text(profile, "provider");
                if (service.isEmpty() || conflicts.contains(service)) {
                    // 钥匙串按服务共享。仅跳过绑定仍会让手选的草稿拿到别的档案的 key。
                    profile.addProperty("provider", draftService(id, keyDir, existing));
                } else {
                    bindable.add(id);
                }
                Atomic.write(mine.resolve(id + ".json"), profile.toString());
            }
            for (var entry : keys.entrySet()) {
                if (conflicts.contains(entry.getKey())) continue;
                Path file = keyDir.resolve(entry.getKey() + ".key");
                if (!Files.exists(file)) Atomic.write(file, entry.getValue());
            }
            int drafts = profiles.size() - bindable.size();
            if (drafts > 0) Constants.LOG.warn("[numen-import] {} profiles left as drafts; check service, URL, protocol and key", drafts);
            restoreBindings(client, bindable);
            Atomic.write(done, "2");
        } catch (IOException | RuntimeException unreadable) {
            // 解析异常可能包含旧文件的正文，不能把它记到日志里。
            Constants.LOG.warn("[numen-import] unable to finish importing legacy provider profiles");
        }
    }

    private static Map<String, JsonObject> uniqueEntries(JsonArray entries) {
        // 同名文件在 Windows 上不区分大小写。重复 id 无法唯一对应同伴，整组跳过。
        Map<String, JsonObject> rows = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var row : entries) {
            if (!(row instanceof JsonObject source)) continue;
            String id = raw(source, "id");
            if (!id.matches("prov_[A-Za-z0-9_-]{1,90}")) continue;
            rows.put(id, rows.containsKey(id) ? null : source);
        }
        rows.values().removeIf(row -> row == null || text(row, "model").isEmpty());
        return rows;
    }

    /** provider 仅在本条可以迁移密钥时填入，其余由写入阶段分配独立的草稿 id。 */
    private static JsonObject convert(String id, JsonObject source, ModelCatalog catalog) {
        LegacyProvider old = preset(raw(source, "provider"));
        String url = raw(source, "base_url");
        if (url.isBlank() && old != null && optionalString(source, "base_url")) url = old.baseUrl();
        String protocol = text(source, "protocol");
        if (protocol.isEmpty()) protocol = old == null ? "chat" : old.protocol();

        // 只带走旧档案实际支持的配置，密钥不进入可分享的 JSON。
        JsonObject draft = new JsonObject();
        String model = text(source, "model");
        draft.addProperty("model", model);
        draft.addProperty("protocol", protocol);
        draft.addProperty("proxy", text(source, "proxy"));
        String effort = text(source, "reasoning_effort");
        draft.addProperty("thinking", effort.isEmpty() || effort.equalsIgnoreCase("auto") ? "adaptive" : effort);
        if (source.has("ctx")) draft.add("ctx", source.get("ctx"));
        if (source.has("token_saver")) draft.add("token_saver", source.get("token_saver"));
        if (source.has("max_out")) draft.add("max_tokens", source.get("max_out"));

        URI endpoint = endpoint(url);
        if (endpoint != null) draft.addProperty("base_url", url);
        if (old != null && endpoint != null && safeTransport(endpoint) && !text(source, "api_key").isEmpty()
                && optionalString(source, "protocol") && protocol.equals(old.protocol())) {
            // 仅原预设与新目录的服务来源一致时共享 key。手填路径、本地服务单独保存。
            var vendor = old.service() == null ? null : catalog.catalog().provider(old.service());
            URI target = vendor == null ? null : endpoint(vendor.baseUrl());
            boolean shared = url.equals(old.baseUrl()) && target != null
                    && endpoint.getScheme().equalsIgnoreCase(target.getScheme())
                    && endpoint.getHost().equalsIgnoreCase(target.getHost()) && endpoint.getPort() == target.getPort();
            draft.addProperty("provider", shared ? old.service() : "token3_" + id);
        }
        JsonObject profile = ProviderLibrary.profileToJson(ProviderLibrary.profileFromJson(draft));
        String name = text(source, "name");
        profile.addProperty("name", name.isEmpty() ? model : name);
        return profile;
    }

    /** 地址要能直接拼接请求路径，不能把认证信息或查询参数带进公开档案。 */
    static URI endpoint(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI uri = URI.create(url);
            return uri.getHost() != null && uri.getPort() != 0 && uri.getPort() <= 65535
                    && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    ? uri : null;
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    static boolean safeTransport(URI uri) {
        String host = uri.getHost();
        return "https".equalsIgnoreCase(uri.getScheme()) || "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host) || "[::1]".equals(host);
    }

    private static Set<String> existingServices(Path library) throws IOException {
        Set<String> services = new HashSet<>();
        if (!Files.isDirectory(library)) return services;
        try (var spaces = Files.newDirectoryStream(library, Files::isDirectory)) {
            for (Path space : spaces) {
                try (var files = Files.newDirectoryStream(space, "*.json")) {
                    for (Path file : files) {
                        if (!Files.isRegularFile(file)) continue;
                        try {
                            String service = ProviderLibrary.read(Files.readString(file)).provider();
                            if (service != null) services.add(service);
                        } catch (RuntimeException invalid) {
                            Constants.LOG.warn("[numen-import] skipped an unreadable existing profile");
                        }
                    }
                }
            }
        }
        return services;
    }

    private static String draftService(String id, Path keyDir, Set<String> existing) {
        String base = "token3_" + id;
        String service = base;
        for (int n = 2; existing.contains(service) || Files.exists(keyDir.resolve(service + ".key")); n++) {
            service = base + "." + n;
        }
        return service;
    }

    /** 删档案不会删绑定。重新占用这个名字也会让已有同伴自动接入。 */
    private static Set<String> boundProfiles(Path companions) throws IOException {
        Set<String> reserved = new HashSet<>();
        if (!Files.isDirectory(companions)) return reserved;
        Io io = Io.direct(e -> { throw e; });
        try (var dirs = Files.newDirectoryStream(companions, Files::isDirectory)) {
            for (Path dir : dirs) {
                var doc = new JsonDoc(dir.resolve(Bindings.FILE), Bindings.FORMAT, io);
                EntryId id = doc.read().map(Bindings::read).orElse(Bindings.NONE).bound(Slot.PROVIDER);
                if (id != null && EntryId.MINE.equals(id.namespace())) reserved.add(id.name());
            }
        }
        return reserved;
    }

    private static void restoreBindings(Path client, Set<String> bindable) throws IOException {
        Path companions = client.resolveSibling("companions");
        if (bindable.isEmpty() || !Files.isDirectory(companions)) return;
        try (var dirs = Files.newDirectoryStream(companions)) {
            for (Path dir : dirs) {
                Path old = dir.resolve(Bindings.FILE);
                if (!Files.isRegularFile(old)) continue;
                try {
                    UUID id = UUID.fromString(dir.getFileName().toString());
                    var data = JsonParser.parseString(Files.readString(old)).getAsJsonObject();
                    String profile = raw(data, "provider");
                    if (!bindable.contains(profile)) continue;
                    Path file = client.resolve("companions").resolve(id.toString()).resolve(Bindings.FILE);
                    var binding = Bindings.NONE.with(Slot.PROVIDER, EntryId.mine(profile)).toJson();
                    binding.addProperty(JsonDoc.VERSION, Bindings.FORMAT.current());
                    if (!Files.exists(file)) Atomic.write(file, binding.toString());
                } catch (IllegalArgumentException | IllegalStateException | JsonParseException malformed) {
                    Constants.LOG.warn("[numen-import] skipped an unreadable legacy binding");
                }
            }
        }
    }

    private static boolean optionalString(JsonObject o, String field) {
        return !o.has(field) || o.get(field).isJsonNull() || o.get(field) instanceof JsonPrimitive p && p.isString();
    }

    private static String raw(JsonObject o, String field) {
        return o.get(field) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "";
    }

    private static String text(JsonObject o, String field) {
        return raw(o, field).strip();
    }
}
