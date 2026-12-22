package com.huawei.hisi.mcp;

import com.huawei.hisi.piagent.PlanStore;
import io.modelcontextprotocol.spec.McpSchema;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springaicommunity.mcp.context.McpSyncRequestContext;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 计划 MCP 工具（2026-12-22，Piora 内核借鉴 E1/E2）：模型把方案提交成可审的版本化文档。
 * 语义对齐 Piora 的 piora_submit_plan / piora_update_steps / piora_update_goal：
 * 提交不授权实施、不打断运行（子进程模型没有 steer）；审批结论与步骤/验收标准都进计划账，
 * 交付审查与返工时引用。验收标准建议逐项带 evidence 字段（验证证据）。
 */
@Component
public class PlanMcpTools {

    private final PlanStore planStore;

    public PlanMcpTools(PlanStore planStore) {
        this.planStore = planStore;
    }

    @McpTool(name = "plan_submit",
            description = "把完整的实施方案提交成一份可审的计划文档（Markdown）。计划按会话版本化保存并进入「待审批」；"
                    + "这只记录不授权实施，也不会打断当前运行——审批结论供交付审查与返工参考。包含：目标、范围、步骤、验证方式、涉及的文件。")
    public McpSchema.CallToolResult submit(McpSyncRequestContext ctx,
                                           @McpToolParam(description = "计划全文（Markdown）") String markdown) {
        return McpToolSupport.ok(planStore.submit(ctx.sessionId(), null, markdown));
    }

    @McpTool(name = "plan_update_steps",
            description = "把任务步骤清单（JSON 数组字符串，每项含 id/title/status）附到最近提交的计划上。")
    public McpSchema.CallToolResult updateSteps(McpSyncRequestContext ctx,
                                                @McpToolParam(description = "步骤清单（JSON 字符串）") String steps) {
        boolean ok = planStore.updateSteps(ctx.sessionId(), steps);
        return ok ? McpToolSupport.ok(Map.of("updated", true))
                : McpToolSupport.error("plan_update_steps", "还没有提交过计划（先调 plan_submit）");
    }

    @McpTool(name = "plan_update_goal",
            description = "把验收标准（JSON 数组字符串，每项含 criterion 与 evidence 字段）附到最近提交的计划上。"
                    + "evidence 是该项通过的验证证据（测试输出/运行结果），没有证据不要标 verified。")
    public McpSchema.CallToolResult updateGoal(McpSyncRequestContext ctx,
                                               @McpToolParam(description = "验收标准（JSON 字符串）") String goal) {
        boolean ok = planStore.updateGoal(ctx.sessionId(), goal);
        return ok ? McpToolSupport.ok(Map.of("updated", true))
                : McpToolSupport.error("plan_update_goal", "还没有提交过计划（先调 plan_submit）");
    }
}
