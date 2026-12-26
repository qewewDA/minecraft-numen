package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.llm.ConvoState.Msg;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.ChatCompat;
import com.dwinovo.numen.api.agent.provider.IToolSpec;
import com.dwinovo.numen.api.agent.provider.LlmToolCall;
import com.dwinovo.numen.api.agent.provider.OpenAIProvider;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 只裁剪这一轮要发出的副本。每积满四条旧消息再批量推进一次,避免每次都改动提示词缓存的前缀。
 * 原文仍供面板、整理记忆、换档和历史重放使用。图片引用、工具调用参数与成败标志都不参与裁剪。
 */
final class HistoryProjection {
    private HistoryProjection() {}

    private static final int BATCH = 4;
    private record Lookup(String name, String args, String content) {}
    private static final int MAX_TOOL_RESULT = 8_000;
    private record Policy(int keepThoughts, int thoughtChars, int keepResults, int resultChars) {}
    private static final Policy BALANCED = new Policy(3, 240, 8, 600);
    private static final Policy AGGRESSIVE = new Policy(1, 120, 4, 300);

    /** 在协议配对之后执行。一个工具结果的调用者总在它之前的最近一条助手消息里。 */
    static List<Msg> apply(List<Msg> messages, LlmEndpoint endpoint, Collection<? extends IToolSpec> specs) {
        return apply(messages, endpoint, specs, null);
    }

    static List<Msg> apply(List<Msg> messages, LlmEndpoint endpoint, Collection<? extends IToolSpec> specs,
                           ToolOutcome.Cache cache) {
        if (messages.isEmpty()) return messages;
        boolean enabled = endpoint.tokenSaver() > 0;
        Policy policy = endpoint.tokenSaver() >= 2 ? AGGRESSIVE : BALANCED;
        int assistants = 0;
        int tools = 0;
        boolean largeOutput = false;
        for (Msg m : messages) {
            if (m instanceof Msg.Assistant) assistants++;
            if (m instanceof Msg.Tool tool) {
                tools++;
                if (tool.content() != null && tool.content().length() > MAX_TOOL_RESULT) largeOutput = true;
            }
        }
        // Anthropic 的思考签名、Responses 的加密条目以及网关透传的结构化思考必须逐字回传。
        int thoughtsLeft = enabled && endpoint.compat() instanceof ChatCompat chat && !chat.anthropicCacheControl()
                ? staged(assistants, policy.keepThoughts()) : 0;
        // 关闭历史裁剪时也要挡住单条极大的工具输出。限制只用于发送,原始结果始终留在历史里。
        int resultsLeft = enabled ? staged(tools, policy.keepResults()) : 0;
        if (thoughtsLeft == 0 && resultsLeft == 0 && !largeOutput && (!enabled || tools < 2)) return messages;
        Set<String> fullNames = new HashSet<>();
        Set<String> lookups = new HashSet<>();
        var documents = new HashSet<Lookup>();
        for (IToolSpec spec : specs) {
            if (spec.keepFullResult()) fullNames.add(spec.name());
            if (spec.keepFullResult() && spec.referenceLookup()) lookups.add(spec.name());
        }
        Set<String> fullIds = new HashSet<>();
        var calls = new HashMap<String, LlmToolCall>();
        LlmToolCall previousCall = null;
        String previousReceipt = null;
        List<Msg> copy = null;
        for (int i = 0; i < messages.size(); i++) {
            Msg original = messages.get(i);
            Msg next = original;
            if (original instanceof Msg.Assistant assistant) {
                fullIds.clear();
                calls.clear();
                for (var call : assistant.turn().toolCalls()) {
                    if (fullNames.contains(call.name())) fullIds.add(call.id());
                    if (enabled && tools >= 2) calls.put(call.id(), call);
                }
                if (thoughtsLeft-- > 0 && assistant.turn().sameOrigin(endpoint.origin())) {
                    next = trimThought(assistant, policy.thoughtChars());
                }
            } else if (original instanceof Msg.Tool tool) {
                int limit = resultsLeft-- > 0 ? policy.resultChars() : MAX_TOOL_RESULT;
                LlmToolCall call = calls.get(tool.toolCallId());
                boolean protect = fullIds.contains(tool.toolCallId());
                // 文档按本请求实际包含的原文去重。新会话、摘要后、工具更名或内容更新都会重新给出全文。
                boolean repeated = false;
                if (protect && call != null && lookups.contains(call.name()) && tool.content() != null
                        && tool.content().length() >= 384 && ToolOutcome.plainSuccess(tool.content(), cache)
                        && !documents.add(new Lookup(call.name(), call.arguments(), tool.content()))) {
                    next = new Msg.Tool(tool.toolCallId(), ToolOutcome.success(
                            "[Identical documentation for this exact query appears in full above. Reuse it.]"));
                } else if (!protect) {
                    String shorter = ToolOutcome.shorten(tool.content(), limit, cache);
                    if (shorter != tool.content()) {
                        next = new Msg.Tool(tool.toolCallId(), shorter);
                    } else if (call != null && previousCall != null && call.name().equals(previousCall.name())
                            && java.util.Objects.equals(call.arguments(), previousCall.arguments())) {
                        String compact = ToolOutcome.repeatedReceipt(tool.content(), previousReceipt, cache);
                        if (compact != null) {
                            repeated = true;
                            next = new Msg.Tool(tool.toolCallId(), compact);
                        }
                    }
                }
                previousCall = protect ? null : call;
                // 已被一般裁剪的文本不能当成完整依据，下一条重新给出真实结果。
                if (!repeated) previousReceipt = next == original ? tool.content() : null;
            } else {
                previousCall = null;
                previousReceipt = null;
            }
            if (next != original) {
                if (copy == null) copy = new ArrayList<>(messages);
                copy.set(i, next);
            }
        }
        return copy == null ? messages : List.copyOf(copy);
    }

    private static int staged(int total, int keep) {
        return Math.max(0, total - keep) / BATCH * BATCH;
    }

    private static Msg trimThought(Msg.Assistant msg, int limit) {
        AssistantTurn turn = msg.turn();
        JsonObject extras = turn.extras();
        if (extras.has("reasoning_details") || extras.has("signature") || extras.has("thinking_signature")) return msg;
        JsonObject copy = null;
        for (String field : OpenAIProvider.REASONING_FIELDS) {
            JsonElement raw = extras.get(field);
            if (raw == null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) continue;
            String text = raw.getAsString();
            String shorter = shorten(text, limit, " [Earlier reasoning shortened.]");
            if (shorter == text) continue;
            if (copy == null) copy = extras.deepCopy();
            copy.addProperty(field, shorter);
        }
        return copy == null ? msg : new Msg.Assistant(new AssistantTurn(
                turn.content(), turn.toolCalls(), copy, turn.reasoning(), turn.origin()));
    }

    /** 连省略标记也计入长度。UTF-16 的代理对不能从中间切开。 */
    static String shorten(String text, int limit, String marker) {
        if (text.length() <= limit) return text;
        int cut = limit - marker.length();
        if (Character.isHighSurrogate(text.charAt(cut - 1))) cut--;
        return text.substring(0, cut) + marker;
    }
}
