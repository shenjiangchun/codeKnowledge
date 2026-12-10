package com.huawei.hisi.runtime;

import java.util.Map;

/**
 * SDD 链阶段执行器缝（v7.0 M2.9）：给定阶段与上下文产出文本产物。
 * 实现：PiChainExecutor（真 LLM，经 pi one-shot）/ EchoChainExecutor（演示与 E2E，无 LLM 开销）。
 */
public interface ChainExecutor {

    /** 阶段上下文：issue 标题、方案、反馈、追问、开发轮次等。 */
    record ChainContext(Long issueId, String title, Map<String, Object> state) {}

    /**
     * 产出一个阶段产物。
     *
     * @param stage 阶段名（plan/spec/tasks/dev/test/answer）
     * @param ctx   上下文（state 含 plan/feedback/question/round）
     */
    String produce(String stage, ChainContext ctx);

    /** 本执行器名（用于转录与调试）。 */
    String name();
}
