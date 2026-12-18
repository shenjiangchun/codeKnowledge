package com.huawei.hisi.ram.nodes;

import java.util.List;
import java.util.Map;

/**
 * 人工门的驳回意见：{@code DagExecutor} 在节点被驳回后重跑时，把意见写进节点输入的 {@code hitl_feedback} 键。
 *
 * <p>在此以前全仓库只有合入分析的一个节点读了它，需求分析的各个节点都没读——决策人写的意见到不了模型，
 * 重跑出来的版本对意见只字不提（2026-12-14 真机实测）。各节点在拼提示词时用这里的方法把意见带进去，
 * 并要求模型逐条回应。
 */
public final class RejectionFeedback {

    /** {@code DagExecutor} 注入节点输入时用的键。 */
    public static final String KEY = "hitl_feedback";

    /** 节点输出里「对驳回意见的逐条回应」的键，模型按这个名字返回，各节点原样带给下游与导出。 */
    public static final String RESPONSES_KEY = "feedback_responses";

    private RejectionFeedback() {
    }

    /** 节点输入里的驳回意见；没有或为空白时返回 null。 */
    public static String of(Map<String, Object> input) {
        if (input == null) {
            return null;
        }
        Object raw = input.get(KEY);
        if (!(raw instanceof String s) || s.isBlank()) {
            return null;
        }
        return s.strip();
    }

    /** 写进提示词的说明段：意见原文必须原样出现，并要求逐条回应。 */
    public static String promptBlock(String feedback) {
        if (feedback == null || feedback.isBlank()) {
            return "";
        }
        return "## 驳回意见（必须逐条回应）\n"
                + "上一版结果被决策人驳回，意见如下，必须逐条回应：\n"
                + feedback.strip() + "\n\n"
                + "要求：逐条回应上面的每一条意见。采纳的，在结果里直接体现，并写明改在了哪里；"
                + "不采纳的，写明理由。回应放进 JSON 的 \"" + RESPONSES_KEY + "\" 字段"
                + "（字符串数组，每一条对应一条意见，简体中文）。\n\n";
    }

    /** 模型返回的逐条回应：只收非空字符串；模型没给时返回空列表。 */
    public static List<String> responsesOf(Map<String, Object> raw) {
        if (raw == null || !(raw.get(RESPONSES_KEY) instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(s -> !s.isBlank())
                .map(String::strip)
                .toList();
    }
}
