package com.huawei.hisi.mcp;

import com.huawei.hisi.piagent.BrowserToolService;
import io.modelcontextprotocol.spec.McpSchema;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 浏览器 MCP 工具（2026-12-22，Piora 内核借鉴 P2）：智能体操作浏览器（agent-browser CLI + 系统 Edge/Chrome）。
 * 感知是结构化文本快照（元素带 @eN 引用），点击/输入按引用操作；截图是兜底。
 * 登录资料在 CLI 自己的浏览器会话里，与用户日常浏览器隔离。
 */
@Component
public class BrowserMcpTools {

    private final BrowserToolService browser;

    public BrowserMcpTools(BrowserToolService browser) {
        this.browser = browser;
    }

    private McpSchema.CallToolResult call(List<String> args, long timeoutSeconds, String tool) {
        BrowserToolService.RunResult result = browser.run(args, timeoutSeconds);
        if (result == null) {
            return McpToolSupport.error(tool, "浏览器不可用（piagent.browser.enabled=false，或 CLI 没装上/机器上没有浏览器）");
        }
        if (result.timedOut() || result.exitCode() != 0) {
            return McpToolSupport.error(tool, result.output());
        }
        return McpToolSupport.ok(result.output());
    }

    @McpTool(name = "browser_open",
            description = "用内置浏览器打开一个网址（新页面/复用当前会话）。之后用 browser_snapshot 看页面结构。"
                    + "登录资料在平台自己的浏览器会话里，不继承用户日常浏览器。")
    public McpSchema.CallToolResult open(@McpToolParam(description = "要打开的完整网址（https://…）") String url) {
        return call(List.of("open", url), 90, "browser_open");
    }

    @McpTool(name = "browser_snapshot",
            description = "拿当前页面的结构化快照：可交互元素带 @eN 引用（click/type 用它定位）。文本、链接、按钮、输入框都会列出来。")
    public McpSchema.CallToolResult snapshot() {
        return call(List.of("snapshot", "-i"), 60, "browser_snapshot");
    }

    @McpTool(name = "browser_click",
            description = "点击快照里的一个元素。ref 必须是 browser_snapshot 返回的引用（@e1 这种）；页面变了要重新快照再点。")
    public McpSchema.CallToolResult click(@McpToolParam(description = "browser_snapshot 返回的元素引用（@e1）") String ref) {
        return call(List.of("click", ref), 60, "browser_click");
    }

    @McpTool(name = "browser_type",
            description = "在聚焦的输入框里输入文字（先用 browser_click 点进输入框）。")
    public McpSchema.CallToolResult type(@McpToolParam(description = "要输入的文字") String text) {
        return call(List.of("type", text), 60, "browser_type");
    }

    @McpTool(name = "browser_screenshot",
            description = "给当前页面截图并保存到平台的浏览器截图目录，返回文件路径（后端看得到，模型看不到图）。")
    public McpSchema.CallToolResult screenshot() {
        return call(List.of("screenshot"), 60, "browser_screenshot");
    }

    @McpTool(name = "browser_close",
            description = "关闭当前浏览器会话。")
    public McpSchema.CallToolResult close() {
        return call(List.of("close"), 30, "browser_close");
    }

    @McpTool(name = "browser_wait_for_user",
            description = "页面需要人工操作（验证码、登录确认、支付等）时调用：把目的写清楚，转人工处理。"
                    + "人工处理完后再继续用 browser_snapshot 看结果。")
    public McpSchema.CallToolResult waitForUser(@McpToolParam(description = "需要人工处理什么（一句话）") String purpose) {
        return McpToolSupport.ok("已转人工等待：请用户处理「" + purpose + "」。处理完成后，用 browser_snapshot 继续。");
    }
}
