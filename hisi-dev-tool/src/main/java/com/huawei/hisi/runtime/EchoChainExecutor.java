package com.huawei.hisi.runtime;

import java.util.Map;

/**
 * 演示/测试执行器（v7.0 M2.9）：无 LLM 开销的固定产物，驱动全链状态机（含失败重试注入）。
 * 标题含 "FLAKY" 的 issue：dev 前两轮返回 FAILED（验证 ≤3 轮重试），第三轮成功。
 */
public class EchoChainExecutor implements ChainExecutor {

    @Override
    public String produce(String stage, ChainContext ctx) {
        Map<String, Object> state = ctx.state();
        return switch (stage) {
            case "plan" -> skillNote(ctx) + pluginNote(ctx)
                    + (state.get("feedback") == null ? "演示方案 v1" : "演示方案 v2（回应驳回）")
                    + "：定位根因并修复\n- 定位：示例\n- 修复：示例";
            case "spec" -> "Spec：实现规格正文（演示）";
            case "tasks" -> "任务：1) 改代码 2) 补测试 3) 跑 E2E";
            case "dev" -> devOutput(ctx);
            case "test" -> "测试/E2E：全部通过（演示）";
            case "answer" -> "追问答复：按已确认方案补充说明（演示）";
            default -> "（演示产物）";
        };
    }

    /** 技能绑定生效的可见标记（E2E 断言点）。 */
    private String skillNote(ChainContext ctx) {
        Object skills = ctx.state().get("skills");
        if (skills instanceof Map<?, ?> map && !map.isEmpty()) {
            return "（绑定技能：" + String.join(", ", map.keySet().stream().map(String::valueOf).toList()) + "）";
        }
        return "";
    }

    /** 插件加载生效的可见标记（v7.0 M5.5：仅启用的插件出现）。 */
    private String pluginNote(ChainContext ctx) {
        Object plugins = ctx.state().get("plugins");
        if (plugins instanceof Map<?, ?> map && !map.isEmpty()) {
            return "（插件：" + map.entrySet().stream()
                    .map(e -> e.getKey() + " v" + e.getValue()).collect(java.util.stream.Collectors.joining(", ")) + "）";
        }
        return "";
    }

    /** FLAKY 注入：前两轮失败、第三轮成功（≤3 轮约束的真机验证点）。 */
    private String devOutput(ChainContext ctx) {
        if (ctx.title() != null && ctx.title().contains("FLAKY")) {
            int round = ctx.state().get("round") instanceof Number n ? n.intValue() : 1;
            if (round < 3) {
                return "FAILED: 演示注入的编译失败（第 " + round + " 轮）";
            }
        }
        return "改动：演示代码修改（echo 模式，无真实文件变更）";
    }

    @Override
    public String name() {
        return "echo";
    }

    /** 产物是演示用的固定文本，不改代码；用来走通从方案到交付的完整流程。 */
    @Override
    public boolean simulated() {
        return true;
    }
}
