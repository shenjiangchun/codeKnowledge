package com.huawei.hisi.runtime;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * SDD 链阶段执行器缝（v7.0 M2.9）：给定阶段与上下文产出文本产物。
 * 实现：TooledPiChainExecutor（带工具：开发、测试两步真改代码）/ PiChainExecutor（只出文字，经 pi one-shot）/
 * EchoChainExecutor（演示与 E2E，无 LLM 开销）。
 */
public interface ChainExecutor {

    /**
     * 阶段执行中的进度说明：写进任务转录，界面上看得到它正在读哪个文件、跑什么命令。
     */
    @FunctionalInterface
    interface Progress {
        void note(String text);
    }

    /**
     * 阶段上下文：issue 标题与描述、最近评论（时间序）、项目代码目录、方案、反馈、追问、开发轮次等；
     * 另带进度回调与取消检查（每次运行现建，不落盘）。
     */
    record ChainContext(Long issueId, String title, String description, List<String> comments,
                        String codeRoot, Map<String, Object> state, Progress progress,
                        BooleanSupplier cancelled) {

        public ChainContext(Long issueId, String title, String description, List<String> comments,
                            String codeRoot, Map<String, Object> state) {
            this(issueId, title, description, comments, codeRoot, state, text -> { }, () -> false);
        }

        /** 只有标题与现场的上下文。 */
        public ChainContext(Long issueId, String title, Map<String, Object> state) {
            this(issueId, title, "", List.of(), null, state);
        }

        /** 报一句进度（写进任务转录）。 */
        public void report(String text) {
            if (progress != null) {
                progress.note(text);
            }
        }

        /** 决策人是否取消了这次任务。 */
        public boolean isCancelled() {
            return cancelled != null && cancelled.getAsBoolean();
        }
    }

    /**
     * 交付物：带工具的执行器把 worktree 里的改动提交到修复分支后给出；拿不出可验收的改动返回 null。
     *
     * @param testSummary       回归结果说明（跑没跑、跑了多少、结果如何）
     * @param pushed            是否已推送到远端；{@code pushNote} 是推送情况的一句话说明
     * @param totalInputTokens  这轮链上 LLM 输入 token 合计（拿不到为 null；用量看板用）
     * @param totalOutputTokens 这轮链上 LLM 输出 token 合计（拿不到为 null；用量看板用）
     */
    record Delivery(String branch, String baseBranch, String commit, List<String> changedFiles,
                    String worktree, String testSummary, boolean pushed, String pushNote,
                    Long totalInputTokens, Long totalOutputTokens) {
    }

    /**
     * 产出一个阶段产物。
     *
     * @param stage 阶段名（plan/spec/tasks/dev/test/answer）
     * @param ctx   上下文（state 含 plan/feedback/question/round）
     */
    String produce(String stage, ChainContext ctx);

    /**
     * 交付：把这一轮的改动落成提交，给出交付物。改不了代码的执行器返回 null，
     * 链引擎据此如实说明「没有产生可验收的改动」，不会宣称交付。
     */
    default Delivery deliver(ChainContext ctx) {
        return null;
    }

    /** 本执行器名（用于转录与调试）。 */
    String name();

    /** 演示/测试执行器：产物固定、不改代码，用来走通完整的交付流程。 */
    default boolean simulated() {
        return false;
    }

    /**
     * 能否真的读写代码并运行测试。既不是演示、又不能改代码的执行器，链引擎不会让它宣称「交付完成」
     * （2026-12-14 真机实测：无工具执行器零改动却把 issue 置为待验收）。
     */
    default boolean canModifyCode() {
        return false;
    }

    /** 能力说明（给界面和日志看）：能不能交付代码、需要项目登记什么。 */
    default String capability() {
        return simulated() ? "演示执行器：走通流程，不改代码" : "只能生成文字，不能读写代码、不能运行测试";
    }
}
