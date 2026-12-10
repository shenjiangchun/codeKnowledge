package com.huawei.hisi.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.controller.LogAnalysisController;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.DetailedAnalysisReport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * log_report / log_report_status 的 reportId 按字符串收：报告 ID 是 18 位雪花号，超出 JS 的安全整数范围，
 * agent 侧按 number 传会丢精度（2026-12-08 全量 E2E 实测：报告追问拿 …720 来查，到后端成了 …700，报告查不到）。
 */
@DisplayName("日志工具的 reportId 不丢精度")
class LogMcpToolsTest {

    private static final long SNOWFLAKE = 385623783953797120L;

    private final LogAnalysisController controller = mock(LogAnalysisController.class);
    private final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    private final LogMcpTools tools = new LogMcpTools(controller, new ObjectMapper(), validator);

    @Test
    void reportIdKeepsAllEighteenDigits() {
        when(controller.getReport(SNOWFLAKE)).thenReturn(ApiResponse.success(
                DetailedAnalysisReport.builder().reportId(SNOWFLAKE).status("completed").build()));

        McpSchema.CallToolResult result = (McpSchema.CallToolResult) tools.logReport(String.valueOf(SNOWFLAKE));

        // 交给控制器的是一位不差的 ID，而不是 JS 取整后的 …700
        verify(controller).getReport(SNOWFLAKE);
        verify(controller, never()).getReport(385623783953797100L);
        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("385623783953797120");
    }

    @Test
    void statusToolParsesTheSameWay() {
        when(controller.getReportStatus(SNOWFLAKE)).thenReturn(ApiResponse.success(Map.of("status", "completed")));

        McpSchema.CallToolResult result = (McpSchema.CallToolResult) tools.logReportStatus(" " + SNOWFLAKE + " ");

        verify(controller).getReportStatus(SNOWFLAKE);
        assertThat(result.isError()).isFalse();
    }

    @Test
    void blankOrNonNumericIdIsAnErrorWithoutTouchingTheController() {
        for (String bad : new String[]{null, "", "   ", "abc", "1.5", "99999999999999999999"}) {
            McpSchema.CallToolResult report = (McpSchema.CallToolResult) tools.logReport(bad);
            McpSchema.CallToolResult status = (McpSchema.CallToolResult) tools.logReportStatus(bad);
            assertThat(report.isError()).as("log_report(%s)", bad).isTrue();
            assertThat(status.isError()).as("log_report_status(%s)", bad).isTrue();
        }
        verify(controller, never()).getReport(anyLong());
        verify(controller, never()).getReportStatus(anyLong());
    }

    @Test
    void businessFailureIsStillReportedAsToolError() {
        when(controller.getReport(SNOWFLAKE)).thenReturn(ApiResponse.error(404, "报告不存在"));

        McpSchema.CallToolResult result = (McpSchema.CallToolResult) tools.logReport(String.valueOf(SNOWFLAKE));

        assertThat(result.isError()).isTrue();
        assertThat(text(result)).contains("报告不存在");
    }

    private static String text(McpSchema.CallToolResult result) {
        return String.valueOf(result.content().get(0));
    }
}
