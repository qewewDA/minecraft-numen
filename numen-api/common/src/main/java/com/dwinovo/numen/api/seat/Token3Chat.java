package com.dwinovo.numen.api.seat;

import com.dwinovo.numen.api.Constants;
import com.dwinovo.numen.api.agent.llm.ConvoState;
import com.dwinovo.numen.api.agent.llm.Rows;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 只迁移可见对话和压缩摘要。旧工具、供应商私有推理和待执行指令不能作为新 Lua 会话的调用重放。 */
final class Token3Chat {
    private Token3Chat() {}

    static List<JsonObject> read(Path directory, String worldId) {
        Path file = directory.resolve("chat.jsonl");
        Path world = directory.resolve("world");
        if (worldId.isBlank() || !Files.isRegularFile(file) || !Files.isRegularFile(world)) return List.of();
        List<JsonObject> result = new ArrayList<>();
        Rows.Writer writer = new Rows.Writer("0.1.3-token3");
        try {
            if (!worldId.equals(Files.readString(world).strip())) return List.of();
            int damaged = 0;
            int visibleMessages = 0;
            try (var reader = Files.newBufferedReader(file)) {
                String text;
                while ((text = reader.readLine()) != null) {
                    if (text.isBlank()) continue;
                    try {
                        JsonObject o = JsonParser.parseString(text).getAsJsonObject();
                        String type = field(o, "type");
                        long time = o.has("ts") ? o.get("ts").getAsLong() : 0L;
                        if ("clear".equals(type)) {
                            writer.restart();
                            result.clear();
                            visibleMessages = 0;
                        } else if ("compact".equals(type) || "compact".equals(field(o, "role"))) {
                            int kept = 0;
                            if (o.get("preserved") instanceof JsonArray tail) {
                                for (var el : tail) {
                                    if (el instanceof JsonObject msg && visible(msg) != null) kept++;
                                }
                            }
                            // 摘要保留的是刚写过的末段，不能将 preserved 再贴一次。
                            visibleMessages = Math.min(kept, visibleMessages);
                            append(result, writer.compact(field(o, "content"), visibleMessages, null), time);
                        } else if (type.isEmpty()) {
                            ConvoState.Msg msg = visible(o);
                            if (msg != null) {
                                append(result, writer.write(msg), time);
                                visibleMessages++;
                            }
                        }
                    } catch (RuntimeException malformed) {
                        damaged++;
                    }
                }
            }
            if (damaged != 0) Constants.LOG.warn("[numen-import] skipped {} malformed legacy chat records", damaged);
        } catch (IOException failed) {
            Constants.LOG.warn("[numen-import] could not read legacy conversation in {}", directory.getFileName());
            return List.of();
        }
        return result;
    }

    private static String field(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static ConvoState.Msg visible(JsonObject row) {
        String body = field(row, "content");
        if (body.isBlank()) return null;
        return switch (field(row, "role")) {
            case "user" -> new ConvoState.Msg.User(body);
            case "assistant" -> new ConvoState.Msg.Assistant(new AssistantTurn(body, List.of(), null));
            default -> null;
        };
    }

    private static void append(List<JsonObject> result, List<JsonObject> rows, long time) {
        for (JsonObject row : rows) {
            if (time > 0) row.addProperty("timestamp", Instant.ofEpochMilli(time).toString());
            result.add(row);
        }
    }
}
