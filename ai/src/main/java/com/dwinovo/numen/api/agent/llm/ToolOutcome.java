package com.dwinovo.numen.api.agent.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具结果的成败判据——单一真源。展示层(聊天流的工具 chip、聊天框字幕)
 * 一律问这里,不各自猜字符串。
 *
 * <h2>判据顺序</h2>
 * <ol>
 *   <li>结果是 JSON 且带布尔 {@code success} → 以它为准。这是
 *       {@code TaskResult} 信封的形状,是唯一权威的失败声明。</li>
 *   <li>以 {@code ERROR} 开头 → 失败。工具抛异常时由派发层兜底写成这个形状。</li>
 *   <li>其余一律不算失败。</li>
 * </ol>
 *
 * <p>第三条是刻意的:多数工具返回的是数据(观察结果/清单/坐标),它们没有
 * "失败"这个概念,拿关键词去猜只会误判——旧实现里 {@code contains("\"error\"")}
 * 让任何正文提到 error 的正常结果都标红,就是这么来的。工具若确实失败却没在
 * 结果里声明,那是工具侧该补 {@code success} 字段,不是展示层猜得更狠。
 */
public final class ToolOutcome {

    private ToolOutcome() {}

    /** 一条成功结果 {@code {"success":true,"message":…}}:只管大脑自己的事的工具(技能、计划、札记)回的就是这个形状。 */
    public static String success(String message) {
        return success(message, List.of());
    }

    /**
     * 一条带图的成功结果 {@code {"success":true,"message":…,"pictures":[{"id":…,"media":…}]}}:信封里只有图的引用,字节不在里面。
     * 过门时被缩过的图各带一句说明({@link KeptPicture#note}),一句一行接在 {@code message} 后面。
     * 没有图时不写 {@code pictures} 字段,与 {@link #success(String)} 逐字节相同。
     */
    public static String success(String message, List<KeptPicture> pictures) {
        StringBuilder text = new StringBuilder(message);
        JsonArray refs = PictureRefs.write(pictures.stream().map(KeptPicture::ref).toList());
        for (KeptPicture kept : pictures) {
            if (!kept.note().isEmpty()) {
                text.append('\n').append(kept.note());
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("message", text.toString());
        if (!refs.isEmpty()) {
            result.add("pictures", refs);
        }
        return result.toString();
    }

    /** 一条失败结果 {@code {"success":false,"message":…}}:不是工具自己回的、由循环替它写下的结果都是这个形状。 */
    public static String failure(String message) {
        JsonObject result = new JsonObject();
        result.addProperty("success", false);
        result.addProperty("message", message);
        return result.toString();
    }

    private static final Parsed NULL_PARSED = new Parsed(null, List.of(), false);

    /** 单次解析后的不可变视图:不暴露可变的 {@link JsonObject}。 */
    record Parsed(String modelText, List<PictureRef> pictures, boolean plainSuccess) {}

    /**
     * 请求级工具结果解析缓存,只作为单次请求的局部变量使用(无全局/线程本地状态)。
     * 避免同一份回执在裁剪、线格式构建与 token 估算中重复反序列化 JSON。
     */
    static final class Cache {
        private final Map<String, Parsed> byContent = new HashMap<>();
        private int parseCount;
        private int hitCount;

        int parseCount() {
            return parseCount;
        }

        int hitCount() {
            return hitCount;
        }

        Parsed read(String result) {
            if (result == null) {
                return NULL_PARSED;
            }
            Parsed cached = byContent.get(result);
            if (cached != null) {
                hitCount++;
                return cached;
            }
            parseCount++;
            Parsed parsed = parse(result);
            byContent.put(result, parsed);
            return parsed;
        }

        void put(String result, Parsed parsed) {
            if (result != null && parsed != null) {
                byContent.put(result, parsed);
            }
        }
    }

    /**
     * 交给模型的那份文字——规则只此一处:把工具结果交给模型的出口(对话历史变成请求时的 {@code WireHistory}、外接智能体拿到的工具结果)
     * 都问这里。结果是信封({@code success} 与 {@code message})就是它的 {@code message},成败已在文字第一行;不是信封的(技能正文、远端 MCP
     * 工具的文字)原样。历史里存的就是信封(界面据 {@code success} 画成败),模型读到的只有它的文字;程序的结构化结局不在信封里,在 {@code Program.Outcome}。
     */
    public static String modelText(String result) {
        return modelText(result, null);
    }

    static String modelText(String result, Cache cache) {
        if (cache != null) {
            return cache.read(result).modelText();
        }
        JsonObject envelope = envelope(result);
        return envelope == null ? result : envelope.get("message").getAsString();
    }

    /** 只替换出站文字,保留图片引用、成功标记及信封里其他字段。解析出的对象不和历史共享。 */
    static String shorten(String result, int limit) {
        return shorten(result, limit, null);
    }

    static String shorten(String result, int limit, Cache cache) {
        if (result == null || result.length() <= limit) return result;
        if (cache != null) {
            Parsed cached = cache.byContent.get(result);
            if (cached != null) {
                String cachedText = cached.modelText();
                if (cachedText.contains("<functions expanded=\"")
                        || cachedText.startsWith("<skill_content ")
                        || cachedText.length() <= limit) {
                    cache.hitCount++;
                    return result;
                }
            }
        }
        JsonObject envelope = envelope(result);
        if (cache != null) cache.parseCount++;
        String text = envelope == null ? result : envelope.get("message").getAsString();
        // 旧会话里保留下来的完整函数声明和技能页,也不能只给模型一个开头。
        if (text.contains("<functions expanded=\"") || text.startsWith("<skill_content ")) {
            if (cache != null) {
                List<PictureRef> refs = envelope == null ? List.of() : immutablePictures(envelope);
                cache.put(result, new Parsed(text, refs, simple(envelope)));
            }
            return result;
        }
        String head = shortenedText(text, limit);
        if (head == text) {
            if (cache != null) {
                List<PictureRef> refs = envelope == null ? List.of() : immutablePictures(envelope);
                cache.put(result, new Parsed(text, refs, simple(envelope)));
            }
            return result;
        }
        if (envelope == null) {
            if (cache != null) {
                cache.put(head, new Parsed(head, List.of(), false));
            }
            return head;
        }
        envelope.addProperty("message", head);
        String out = envelope.toString();
        if (cache != null) {
            cache.put(out, new Parsed(head, immutablePictures(envelope), simple(envelope)));
        }
        return out;
    }

    // 大段 stderr 会把最后实际交付的数量挤出窗口。留首行、部分动作账和结尾摘要。
    private static String shortenedText(String text, int limit) {
        if (text.length() <= limit) return text;
        String marker = "\n[Tool result shortened. Request details if needed.]";
        int returned = text.lastIndexOf("\nreturned: ");
        if (limit >= 240 && text.startsWith("ok · ") && text.contains("\nstderr:\n") && returned >= limit / 2) {
            int end = text.indexOf("\nstdout:\n", returned);
            if (end < 0) end = text.length();
            String summary = text.substring(returned, end);
            String tail = HistoryProjection.shorten(summary, limit / 3, " [partial]");
            if (returned > limit - marker.length() - tail.length()) marker += tail;
        }
        return HistoryProjection.shorten(text, limit, marker);
    }

    private static boolean simple(JsonObject envelope) {
        return envelope != null && envelope.size() == 2 && envelope.get("success").getAsBoolean();
    }

    static boolean plainSuccess(String content, Cache cache) {
        return content != null && (cache == null ? parse(content) : cache.read(content)).plainSuccess();
    }

    /** 当前回执的状态行必须原样保留。只把同一调用连续返回的相同数据换成引用。 */
    static String repeatedReceipt(String content) {
        return repeatedReceipt(content, content, null);
    }

    private static final java.util.regex.Pattern OK =
            java.util.regex.Pattern.compile("ok · ([0-9]+ calls?) · [0-9]+ s");

    static String repeatedReceipt(String content, String full, Cache cache) {
        if (content == null || full == null || full.length() < 256 || content.length() < 256 || content.length() > 8_000
                || full.length() > 8_000 || !plainSuccess(content, cache)) return null;
        String message = modelText(content, cache);
        int end = message.indexOf('\n');
        if (end < 0 || end > 120 || message.length() < 256 || message.contains("\nstderr:\n")
                || message.contains("<functions expanded=") || message.contains("<skill_content ")) return null;
        String head = message.substring(0, end);
        var now = OK.matcher(head);
        if (!now.matches()) return null;
        if (!content.equals(full)) {
            if (!plainSuccess(full, cache)) return null;
            String original = modelText(full, cache);
            int split = original.indexOf('\n');
            if (split < 0 || split > 120 || original.length() - split != message.length() - end
                    || !message.regionMatches(end, original, split, message.length() - end)) return null;
            var before = OK.matcher(original.substring(0, split));
            if (!before.matches() || !now.group(1).equals(before.group(1))) return null;
        }
        return success(head + "\n[Data identical to the last full result of this consecutive series. This call ran too.]");
    }

    /** 这条结果带的图的引用,按信封里的顺序;不是信封或没带图是空表。 */
    public static List<PictureRef> pictures(String result) {
        return pictures(result, null);
    }

    static List<PictureRef> pictures(String result, Cache cache) {
        if (cache != null) {
            return cache.read(result).pictures();
        }
        JsonObject envelope = envelope(result);
        return envelope == null ? List.of() : PictureRefs.read(envelope.get("pictures"));
    }

    private static Parsed parse(String result) {
        JsonObject envelope = envelope(result);
        if (envelope == null) {
            return new Parsed(result, List.of(), false);
        }
        return new Parsed(envelope.get("message").getAsString(), immutablePictures(envelope), simple(envelope));
    }

    private static List<PictureRef> immutablePictures(JsonObject envelope) {
        List<PictureRef> refs = PictureRefs.read(envelope.get("pictures"));
        return refs.isEmpty() ? List.of() : List.copyOf(refs);
    }

    /** 结果是 {@code {"success": 布尔, "message": 字符串, …}} 的信封就是它;不是是 null。 */
    private static JsonObject envelope(String result) {
        if (result == null || !result.stripLeading().startsWith("{")) {
            return null;
        }
        try {
            JsonElement parsed = JsonParser.parseString(result);
            if (!parsed.isJsonObject()) {
                return null;
            }
            JsonObject obj = parsed.getAsJsonObject();
            JsonElement success = obj.get("success");
            JsonElement message = obj.get("message");
            boolean envelope = success != null && success.isJsonPrimitive() && success.getAsJsonPrimitive().isBoolean()
                    && message != null && message.isJsonPrimitive() && message.getAsJsonPrimitive().isString();
            return envelope ? obj : null;
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    /** 这条工具结果是否宣告了失败。 */
    public static boolean failed(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        String trimmed = content.stripLeading();
        if (trimmed.startsWith("ERROR")) {
            return true;
        }
        if (!trimmed.startsWith("{")) {
            return false;
        }
        try {
            JsonElement parsed = JsonParser.parseString(trimmed);
            if (!parsed.isJsonObject()) {
                return false;
            }
            JsonObject obj = parsed.getAsJsonObject();
            JsonElement success = obj.get("success");
            return success != null && success.isJsonPrimitive()
                    && success.getAsJsonPrimitive().isBoolean()
                    && !success.getAsBoolean();
        } catch (RuntimeException notJson) {
            return false;   // 半截 JSON / 非法转义:不是失败声明,按正常结果对待
        }
    }
}
