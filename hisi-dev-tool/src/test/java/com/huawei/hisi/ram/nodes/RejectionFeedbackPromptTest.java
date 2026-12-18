package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.nodes.impl.ClaudeClarifyLlmClient;
import com.huawei.hisi.ram.nodes.impl.ClaudeImplementLlmClient;
import com.huawei.hisi.ram.nodes.impl.StubClarifyLlmClient;
import com.huawei.hisi.ram.nodes.impl.StubImplementLlmClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 需求分析各节点读人工门的驳回意见（{@code DagExecutor} 注入到节点输入的 {@code hitl_feedback}）。
 * 用假模型客户端截获提示词：意见原文必须在，并要求逐条回应；没被驳回时提示词里没有这一段。
 * 执行方式（pi 会话）不在测试范围内，这里只验证提示词与归一化。
 */
@DisplayName("RAM 节点的提示词带驳回意见")
class RejectionFeedbackPromptTest {

    private static final String REQUEST = "给技能列表加 riskLevel 过滤";
    private static final String FEEDBACK = "1. 验收标准漏了空列表的场景\n2. 影响面不该包含 SkillController";

    /** 澄清阶段：把 protected 的拼提示词与归一化暴露出来。 */
    private static final class OpenClarify extends ClaudeClarifyLlmClient {
        OpenClarify() {
            super(new StubClarifyLlmClient());
        }

        String prompt(Map<String, Object> hints) {
            return buildUserPrompt(REQUEST, List.of("/proj/a"), hints, List.of());
        }

        Map<String, Object> normalize(Map<String, Object> raw) {
            return normalize(raw, REQUEST, List.of("/proj/a"), Map.of());
        }
    }

    /** 实现方案阶段：同上。 */
    private static final class OpenImplement extends ClaudeImplementLlmClient {
        OpenImplement() {
            super(new StubImplementLlmClient());
        }

        String prompt(Map<String, Object> impactOutput) {
            return buildUserPrompt(impactOutput, List.of("AC1"));
        }

        Map<String, Object> normalize(Map<String, Object> raw) {
            return normalize(raw, Map.of(), List.of("AC1"), null);
        }
    }

    @Test
    @DisplayName("澄清节点：驳回原文写进提示词，并要求逐条回应")
    void clarifyPromptCarriesTheRejectionVerbatim() {
        String prompt = new OpenClarify().prompt(Map.of(RejectionFeedback.KEY, FEEDBACK));

        assertThat(prompt)
                .contains("上一版结果被决策人驳回，意见如下，必须逐条回应：")
                .contains(FEEDBACK)
                .contains(RejectionFeedback.RESPONSES_KEY)
                .contains("必须逐条回应");
    }

    @Test
    @DisplayName("澄清节点：没有被驳回时提示词里没有驳回段落")
    void clarifyPromptHasNoRejectionSectionWhenNotRejected() {
        String prompt = new OpenClarify().prompt(Map.of("projectHints", List.of("/proj/a")));

        assertThat(prompt).doesNotContain("驳回");
    }

    @Test
    @DisplayName("澄清节点：模型返回的逐条回应原样带给下游")
    void clarifyNormalizeKeepsTheResponses() {
        Map<String, Object> out = new OpenClarify().normalize(new LinkedHashMap<>(Map.of(
                "intent", "x",
                RejectionFeedback.RESPONSES_KEY, List.of("已补上空列表场景，见 AC3", "不采纳第 2 条：SkillController 必须一起改"))));

        assertThat(out.get(RejectionFeedback.RESPONSES_KEY))
                .isEqualTo(List.of("已补上空列表场景，见 AC3", "不采纳第 2 条：SkillController 必须一起改"));
    }

    @Test
    @DisplayName("澄清节点：模型没回应时不带这个键")
    void clarifyNormalizeOmitsEmptyResponses() {
        Map<String, Object> out = new OpenClarify().normalize(Map.of("intent", "x"));

        assertThat(out).doesNotContainKey(RejectionFeedback.RESPONSES_KEY);
    }

    @Test
    @DisplayName("实现方案节点：驳回意见单独成段、只出现一次，不再混在影响分析的转储里")
    void implementPromptCarriesTheRejectionOnce() {
        Map<String, Object> impactOutput = new LinkedHashMap<>();
        impactOutput.put("methods_to_modify", List.of(Map.of("className", "SkillService", "methodName", "list")));
        impactOutput.put(RejectionFeedback.KEY, FEEDBACK);

        String prompt = new OpenImplement().prompt(impactOutput);

        assertThat(prompt)
                .contains("上一版结果被决策人驳回，意见如下，必须逐条回应：")
                .contains("验收标准漏了空列表的场景")
                .contains("这是上一版实现方案被驳回后的重做")
                .doesNotContain("hitl_feedback=");
        assertThat(prompt.split("验收标准漏了空列表的场景", -1))
                .as("意见只出现一次")
                .hasSize(2);
    }

    @Test
    @DisplayName("实现方案节点：没有被驳回时提示词里没有驳回段落")
    void implementPromptHasNoRejectionSectionWhenNotRejected() {
        String prompt = new OpenImplement().prompt(Map.of("risk", Map.of("level", "LOW")));

        assertThat(prompt).doesNotContain("驳回");
    }

    @Test
    @DisplayName("实现方案节点：模型返回的逐条回应原样带给下游")
    void implementNormalizeKeepsTheResponses() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("biz_plan", Map.of("steps", List.of("修改 SkillService#list")));
        raw.put(RejectionFeedback.RESPONSES_KEY, List.of("第 1 条已采纳：新增 AC3"));

        Map<String, Object> out = new OpenImplement().normalize(raw);

        assertThat(out.get(RejectionFeedback.RESPONSES_KEY)).isEqualTo(List.of("第 1 条已采纳：新增 AC3"));
    }
}
