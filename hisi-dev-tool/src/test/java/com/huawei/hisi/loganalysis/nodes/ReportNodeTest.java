package com.huawei.hisi.loganalysis.nodes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * ReportNode 组装报告的确定性行为：errorSummary 全部来自 ParseNode 的 parsedError（不是模型输出），
 * 置信度与 v1 同口径（综合置信度缺失时用 Round1 的 patternConfidence，不再出「unknown 与正文矛盾」的卡片）。
 */
@DisplayName("ReportNode：报告组装")
class ReportNodeTest {

    private ReportNode node = new ReportNode();

    @Test
    @DisplayName("置信度：analysisConfidence 缺失时用 patternConfidence（v1 口径），不出 unknown")
    void confidenceFallsBackToPatternConfidence() {
        Map<String, Object> input = Map.of(
                "parsedError", Map.of("errorType", "NullPointerException", "rootCauseException", "NullPointerException"),
                "rootCauseAnalysis", "## 根因\n\n空指针",
                "patternConfidence", "medium",
                "fixSuggestions", List.of());
        Map<String, Object> out = node.execute(input);
        Map<?, ?> rootCause = (Map<?, ?>) ((Map<?, ?>) out.get("finalReport")).get("rootCauseAnalysis");
        assertEquals("medium", rootCause.get("confidence"));
    }

    @Test
    @DisplayName("置信度：analysisConfidence 显式 unknown 时同样回退 patternConfidence")
    void explicitUnknownAlsoFallsBack() {
        Map<String, Object> input = Map.of(
                "rootCauseAnalysis", "## 根因\n\n分析内容",
                "analysisConfidence", "unknown",
                "patternConfidence", "high",
                "fixSuggestions", List.of());
        Map<String, Object> out = node.execute(input);
        Map<?, ?> rootCause = (Map<?, ?>) ((Map<?, ?>) out.get("finalReport")).get("rootCauseAnalysis");
        assertEquals("high", rootCause.get("confidence"));
    }

    @Test
    @DisplayName("置信度：两者都有时 analysisConfidence 优先")
    void analysisConfidenceWinsWhenPresent() {
        Map<String, Object> input = Map.of(
                "rootCauseAnalysis", "## 根因\n\n分析内容",
                "analysisConfidence", "low",
                "patternConfidence", "high",
                "fixSuggestions", List.of());
        Map<String, Object> out = node.execute(input);
        Map<?, ?> rootCause = (Map<?, ?>) ((Map<?, ?>) out.get("finalReport")).get("rootCauseAnalysis");
        assertEquals("low", rootCause.get("confidence"));
    }

    @Test
    @DisplayName("置信度：两者都没有时维持 unknown")
    void staysUnknownWhenNothingAvailable() {
        Map<String, Object> input = Map.of(
                "rootCauseAnalysis", "## 根因\n\n分析内容",
                "fixSuggestions", List.of());
        Map<String, Object> out = node.execute(input);
        Map<?, ?> rootCause = (Map<?, ?>) ((Map<?, ?>) out.get("finalReport")).get("rootCauseAnalysis");
        assertEquals("unknown", rootCause.get("confidence"));
    }

    @Test
    @DisplayName("errorSummary 全部来自 parsedError 的确定性字段，模型不参与")
    void errorSummaryComesFromParsedErrorOnly() {
        Map<String, Object> input = Map.of(
                "parsedError", Map.of(
                        "errorType", "ConnectException",
                        "rootCauseException", "ConnectException",
                        "fullMessage", "feign.RetryableException: Connection refused ...",
                        "stackTrace", "at feign.SynchronousMethodHandler.invoke(...)"),
                "rootCauseAnalysis", "## 根因\n\n对端不可达",
                "analysisConfidence", "high",
                "fixSuggestions", List.of());
        Map<String, Object> out = node.execute(input);
        Map<?, ?> summary = (Map<?, ?>) ((Map<?, ?>) out.get("finalReport")).get("errorSummary");
        assertEquals("ConnectException", summary.get("errorType"));
        assertEquals("ConnectException", summary.get("rootCauseException"));
        assertEquals("feign.RetryableException: Connection refused ...", summary.get("message"));
        assertEquals("at feign.SynchronousMethodHandler.invoke(...)", summary.get("stackTracePreview"));
    }
}
