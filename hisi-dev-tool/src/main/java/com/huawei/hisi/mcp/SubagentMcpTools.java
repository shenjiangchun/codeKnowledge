package com.huawei.hisi.mcp;

import com.huawei.hisi.piagent.SubagentRuntime;
import io.modelcontextprotocol.spec.McpSchema;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springaicommunity.mcp.context.McpSyncRequestContext;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 子代理 MCP 工具（2026-12-22，Piora 内核借鉴 P2）：主代理把独立任务拆给子代理。
 * 契约对齐 Piora 的 Agent / SendMessage / TaskOutput / TaskStop（参数名与语义一致），
 * 但实现完全在 Java 侧：每次 launch 都是后端用同一个启动原语起的一个独立 pi 会话。
 * 子代理结果截断 8000 字符；完整转录在后端 pi 配置目录的会话记录里。
 */
@Component
public class SubagentMcpTools {

    private final SubagentRuntime runtime;

    public SubagentMcpTools(SubagentRuntime runtime) {
        this.runtime = runtime;
    }

    @McpTool(name = "subagent_launch",
            description = "把一项独立任务交给一个子代理去完成，拿回它的最终结论。适合：需要多步独立探索/实现、"
                    + "与主线并行的工作。子代理在同一个工作目录里跑，工具与主代理一致但不能再拆子代理。"
                    + "run_in_background=true 时马上返回 agentId（后台跑），之后用 subagent_output(task_id=agentId, block=true) 等结果。")
    public McpSchema.CallToolResult launch(McpSyncRequestContext ctx,
                                           @McpToolParam(description = "子任务的一句话描述") String description,
                                           @McpToolParam(description = "给子代理的完整任务说明：目标、范围、文件归属、产出要求") String prompt,
                                           @McpToolParam(required = false, description = "子代理类型（预留，暂不影响行为）") String subagentType,
                                           @McpToolParam(required = false, description = "true = 后台跑（马上返回 agentId）") Boolean runInBackground) {
        return McpToolSupport.ok(runtime.launch(ctx.sessionId(), description, prompt,
                Boolean.TRUE.equals(runInBackground)));
    }

    @McpTool(name = "subagent_send",
            description = "继续一个已结束的子代理：带着它上一轮的完整上下文接着做（续跑，不重放）。只有本会话发起的子代理可继续。")
    public McpSchema.CallToolResult send(McpSyncRequestContext ctx,
                                         @McpToolParam(description = "子代理 id（subagent_launch 返回的 agentId）") String to,
                                         @McpToolParam(description = "继续的消息") String message) {
        return McpToolSupport.ok(runtime.continueTask(ctx.sessionId(), to, message));
    }

    @McpTool(name = "subagent_output",
            description = "读一个子代理的结果；它还在跑时，block=true 会一直等到它完成。后台任务的完成不会自动通知，需要主动来取。")
    public McpSchema.CallToolResult output(McpSyncRequestContext ctx,
                                           @McpToolParam(description = "子代理 id") String taskId,
                                           @McpToolParam(required = false, description = "true = 还没跑完就等它完成") Boolean block) {
        return McpToolSupport.ok(runtime.output(ctx.sessionId(), taskId, Boolean.TRUE.equals(block)));
    }

    @McpTool(name = "subagent_stop",
            description = "停止一个后台子代理。已完成的工作不撤销。")
    public McpSchema.CallToolResult stop(McpSyncRequestContext ctx,
                                         @McpToolParam(description = "子代理 id") String taskId) {
        return McpToolSupport.ok(runtime.stop(ctx.sessionId(), taskId));
    }
}
