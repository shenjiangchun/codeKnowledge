package com.huawei.hisi.mcp;

import com.huawei.hisi.piagent.BrowserToolService;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 浏览器工具的形态：命令透传 CLI、非零/超时/不可用都变成带原因的 MCP 错误、wait_for_user 转人工。
 */
@DisplayName("BrowserMcpTools maps to agent-browser commands")
class BrowserMcpToolsTest {

    private final BrowserToolService browser = mock(BrowserToolService.class);
    private final BrowserMcpTools tools = new BrowserMcpTools(browser);

    @Test
    @DisplayName("打开页面：命令透传，成功输出原样返回")
    void openPassesTheUrlThroughAndReturnsTheOutput() {
        when(browser.run(any(), anyLong())).thenReturn(new BrowserToolService.RunResult(0, "✓ Example Domain", false));

        McpSchema.CallToolResult result = tools.open("https://example.com");

        assertThat(result.isError()).isFalse();
        assertThat(result.toString()).contains("Example Domain");
        verify(browser).run(any(), anyLong());
    }

    @Test
    @DisplayName("CLI 不可用 / 命令失败：带原因的 MCP 错误")
    void unavailableOrFailedCommandsBecomeErrors() {
        when(browser.run(any(), anyLong())).thenReturn(null);
        assertThat(tools.snapshot().isError()).isTrue();
        assertThat(tools.snapshot().toString()).contains("浏览器不可用");

        when(browser.run(any(), anyLong())).thenReturn(new BrowserToolService.RunResult(1, "没有可用的浏览器", false));
        assertThat(tools.snapshot().isError()).isTrue();
        assertThat(tools.snapshot().toString()).contains("没有可用的浏览器");
    }

    @Test
    @DisplayName("wait_for_user：不调 CLI，直接转人工提示")
    void waitForUserDoesNotTouchTheCli() {
        McpSchema.CallToolResult result = tools.waitForUser("完成验证码");

        assertThat(result.isError()).isFalse();
        assertThat(result.toString()).contains("完成验证码").contains("browser_snapshot");
        verify(browser, org.mockito.Mockito.never()).run(any(), anyLong());
    }
}
