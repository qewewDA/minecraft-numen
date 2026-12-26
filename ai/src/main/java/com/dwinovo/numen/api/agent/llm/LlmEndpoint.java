package com.dwinovo.numen.api.agent.llm;

import com.dwinovo.numen.api.agent.catalog.Api;
import com.dwinovo.numen.api.agent.catalog.ThinkingLevel;
import com.dwinovo.numen.api.agent.catalog.ThinkingTable;
import com.dwinovo.numen.api.agent.http.HttpLlmTransport;
import com.dwinovo.numen.api.agent.provider.AssistantTurn;
import com.dwinovo.numen.api.agent.provider.Compat;
import com.dwinovo.numen.api.agent.provider.Compats;
import com.dwinovo.numen.api.agent.provider.LlmProvider;
import com.dwinovo.numen.api.agent.provider.ModelSpec;
import com.dwinovo.numen.api.agent.provider.RequestOptions;
import com.dwinovo.numen.api.agent.provider.ThinkingPlan;

import com.google.gson.JsonObject;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 档案 + 目录解析出来的结果:一次请求要用的一切(去哪、用什么协议和兼容项、哪个型号及其能力、
 * 玩家的生成参数、窗口多大)。只由 {@link EndpointResolver} 一处造出来;请求、压缩阈值、界面显示
 * 都从同一个结果取,谁也不再自己去查目录。
 *
 * <p>也是客户端缓存的键:相同的端点值得到同一个客户端(客户端持有 HTTP 连接池,值得复用)。
 *
 * @param providerId    厂家 id
 * @param baseUrl       接口基址(不含 {@code /chat/completions} 之类的路径段);可能为空——厂家没有固定地址又没填
 * @param headers       厂家要求的额外报头
 * @param apiKey        密钥,已去首尾空白——复制来的 key 常带空格或换行,发出去就是一个错的 key
 * @param proxy         代理 {@code host:port};空 = 直连
 * @param model         型号及其能力
 * @param contextWindow 上下文窗口(token):压缩闸门与水位显示的唯一口径;没解析出端点时是 0
 * @param compat        这个端点的兼容项,同时决定协议
 * @param options       玩家的生成参数
 * @param reserveTokens 整理记忆的预留:上下文超过 窗口 − 预留 就整理(档案没填是 {@link EndpointResolver#DEFAULT_RESERVE_TOKENS})
 * @param keepRecentTokens 整理时原文保留的近段预算(档案没填是 {@link EndpointResolver#DEFAULT_KEEP_RECENT_TOKENS})
 * @param tokenSaver 历史裁剪档位,随档案进缓存键,同一厂家两份档案可各选各的
 */
public record LlmEndpoint(String providerId, String baseUrl, Map<String, String> headers, String apiKey,
                          String proxy, ModelSpec model, int contextWindow, Compat compat,
                          RequestOptions options, int reserveTokens, int keepRecentTokens, int tokenSaver) {

    public LlmEndpoint(String providerId, String baseUrl, Map<String, String> headers, String apiKey,
                       String proxy, ModelSpec model, int contextWindow, Compat compat,
                       RequestOptions options, int reserveTokens, int keepRecentTokens) {
        this(providerId, baseUrl, headers, apiKey, proxy, model, contextWindow, compat,
                options, reserveTokens, keepRecentTokens, ConnectionProfile.DEFAULT_TOKEN_SAVER);
    }

    public LlmEndpoint {
        apiKey = apiKey == null ? "" : apiKey.strip();
        headers = Map.copyOf(headers);
    }

    /** 什么都没解析出来的端点(档案不存在):没地址、没密钥,两种“发不了”的判断照常成立。 */
    public static LlmEndpoint unresolved(String proxy) {
        return new LlmEndpoint("", "", Map.of(), "", proxy,
                new ModelSpec("", ThinkingTable.AUTO_ONLY, true, false), 0,
                Compats.resolve(Api.CHAT, "", "", "", ThinkingTable.AUTO_ONLY, null), RequestOptions.NONE,
                EndpointResolver.DEFAULT_RESERVE_TOKENS, EndpointResolver.DEFAULT_KEEP_RECENT_TOKENS);
    }

    public boolean hasApiKey() {
        return !apiKey.isEmpty();
    }

    public boolean hasUrl() {
        return baseUrl != null && !baseUrl.isBlank();
    }

    public Api api() {
        return compat.api();
    }

    /** 这个端点上这个型号的思考计划:界面列哪几档、请求写什么,都问它(与协议实现问的是同一个)。 */
    public ThinkingPlan thinkingPlan() {
        return ThinkingPlan.of(model.thinking(), compat).withAdaptive();
    }

    /** 档案选的档位在这个端点上生效的那一档,连同它实际会发什么;这个型号不提供的档位是自动。 */
    public ThinkingPlan.Step thinkingStep() {
        return thinkingPlan().stepFor(options.thinking());
    }

    /**
     * 回合的出处戳:{@code 协议/厂家/型号}。回合带着它落盘,换绑之后认得出哪些私货不是自家的
     * (同一个厂家的另一个型号、同一个型号的另一个厂家,私货都不通用)。
     */
    public String origin() {
        return api().id() + "/" + providerId + "/" + model.id();
    }

    /** 今天这个窗口里,上下文超过多少就该整理记忆。 */
    public int compactionThreshold() {
        return contextWindow - reserveTokens;
    }

    /**
     * 这一次请求真正发的生成参数:输出上限取玩家设的(没设就是型号的输出上限),再收到不超过窗口里还剩的量
     * (窗口 − 请求输入的估计 − {@value #OUTPUT_SAFETY_TOKENS} 的余量,至少 1)——普通一轮与整理的摘要都这样定,
     * 请求本身很大时输出不会超出窗口。Anthropic 预算思考会把 budget_tokens 叠在 max_tokens 之上,
     * 剩余空间不足时先压缩正文上限,连预算都放不下时退回 {@link ThinkingLevel#AUTO}。
     * 上限和窗口都不知道时不发,吃服务端和协议的缺省。
     *
     * @param inputTokens 这次请求的输入(历史、系统提示、工具表)按 {@link CompactSplit} 那把尺估的量
     */
    public RequestOptions optionsFor(int inputTokens) {
        return fitOptions(inputTokens, options.thinking());
    }

    /** 只替换本次请求的生成参数,不修改由多个同伴共用的档案、端点或连接池。 */
    RequestOptions optionsFor(int inputTokens, ThinkingBudget budget) {
        ThinkingLevel thinking = options.thinking() == ThinkingLevel.ADAPTIVE
                ? budget.resolve(thinkingPlan()) : options.thinking();
        return fitOptions(inputTokens, thinking);
    }

    private RequestOptions fitOptions(int inputTokens, ThinkingLevel thinking) {
        RequestOptions target = thinking == options.thinking()
                ? options : new RequestOptions(options.temperature(), options.maxTokens(), thinking);
        int desired = target.maxTokens() > 0 ? target.maxTokens() : model.thinking().maxOutput();
        if (desired <= 0 || contextWindow <= 0) {
            return target;
        }
        long room = Math.max(1, (long) contextWindow - inputTokens - OUTPUT_SAFETY_TOKENS);
        int maxTokens = (int) Math.min(desired, room);
        if (api() == Api.ANTHROPIC) {
            ThinkingPlan.Wire wire = ThinkingPlan.of(model.thinking(), compat).wireFor(thinking);
            if (wire.kind() == ThinkingPlan.Wire.Kind.BUDGET) {
                int budgetTokens = wire.tokens();
                if ((long) maxTokens + budgetTokens > room) {
                    long remainingForText = room - budgetTokens;
                    if (remainingForText >= 1) {
                        maxTokens = (int) remainingForText;
                    } else {
                        return new RequestOptions(target.temperature(), maxTokens, ThinkingLevel.AUTO);
                    }
                }
            }
        }
        return target.withMaxTokens(maxTokens);
    }

    /** 输出上限留给窗口的余量:输入的估计是粗的。 */
    private static final int OUTPUT_SAFETY_TOKENS = 4096;

    /**
     * 一条助手回合发给这个端点时的线格式——请求怎么写它、压缩估算按什么量它,都问这一处。
     * 上一家的私货(思考签名、reasoning_content)只有产它的那家认:出处对不上就脱掉再发,
     * 原样递过去轻则浪费,重则被 400 拒,而换绑模型是面板上一个按钮的事。
     */
    public List<JsonObject> assistantWireItems(AssistantTurn turn) {
        return LlmProvider.of(compat).assistantToRequestItems(
                turn.sameOrigin(origin()) ? turn : turn.withoutProviderPrivateFields());
    }

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "x-api-key", "api-key", "cookie", "proxy-authorization");

    private static String redactHeaders(Map<String, String> headers) {
        if (headers.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var e : headers.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            String k = e.getKey();
            String v = e.getValue();
            boolean sensitive = k != null && SENSITIVE_HEADERS.contains(k.toLowerCase(Locale.ROOT));
            sb.append(k).append('=').append(sensitive ? (v == null || v.isBlank() ? "" : "***") : v);
        }
        return sb.append('}').toString();
    }

    @Override
    public String toString() {
        String redactedKey = apiKey == null || apiKey.isBlank() ? "" : "***";
        return "LlmEndpoint[providerId=" + providerId
                + ", baseUrl=" + HttpLlmTransport.redactUrl(baseUrl)
                + ", headers=" + redactHeaders(headers)
                + ", apiKey=" + redactedKey
                + ", proxy=" + HttpLlmTransport.redactProxy(proxy)
                + ", model=" + model
                + ", contextWindow=" + contextWindow
                + ", compat=" + compat
                + ", options=" + options
                + ", reserveTokens=" + reserveTokens
                + ", keepRecentTokens=" + keepRecentTokens
                + ", tokenSaver=" + tokenSaver
                + "]";
    }
}
