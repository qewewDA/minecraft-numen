package com.dwinovo.numen.api.agent.provider;

import java.util.Map;

/**
 * 工具在 LLM 侧的只读描述面——provider 序列化 {@code tools} 数组所需的
 * 全部信息,以及结果能否裁剪。工具怎么执行、在哪个进程执行,是 Numen API 侧
 * {@code NumenTool} 的事,连接层全盲。
 */
public interface IToolSpec {

    /** Tool name as the LLM sees it. {@code snake_case}. */
    String name();

    /**
     * Description shown to the LLM — the single biggest lever on whether the model
     * picks this tool correctly. Cover what it does, WHEN to use it (and when not),
     * what each non-obvious parameter means, and any caveat.
     */
    String description();

    /** JSON Schema (OpenAI tool-parameter dialect) for the tool's arguments. */
    Map<String, Object> parameterSchema();

    /** 纯查询的 API 资料。同一请求已有相同调用的完整原文时，才可引用那一份。 */
    default boolean referenceLookup() {
        return false;
    }

    /** 结果是后续步骤要照着用的完整说明(如接口签名、技能页)时,请求不能丢掉尾部。 */
    default boolean keepFullResult() {
        return false;
    }
}
