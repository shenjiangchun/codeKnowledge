package com.huawei.hisi.runtime;

import com.huawei.hisi.agentcli.CliRunRequest;
import com.huawei.hisi.agentcli.CliRunResult;
import com.huawei.hisi.agentcli.PiCliAdapter;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Path;
import java.util.Map;

/**
 * 真 LLM 执行器（v7.0 M2.9）：pi one-shot（无工具、关思考），按阶段拼提示词。
 */
@Slf4j
public class PiChainExecutor implements ChainExecutor {

    private final PiCliAdapter pi;

    public PiChainExecutor(PiCliAdapter pi) {
        this.pi = pi;
    }

    @Override
    public String produce(String stage, ChainContext ctx) {
        String prompt = promptFor(stage, ctx);
        CliRunResult result = pi.run(CliRunRequest.of(prompt, workdirOf(ctx), CliRunRequest.DEFAULT_DEADLINE_MS));
        if (!result.ok()) {
            return "FAILED: " + result.error();
        }
        return result.output();
    }

    private Path workdirOf(ChainContext ctx) {
        return Path.of(System.getProperty("java.io.tmpdir"));
    }

    private String promptFor(String stage, ChainContext ctx) {
        Map<String, Object> state = ctx.state();
        String base = "你是修复流水线里的执行 agent。issue：\"" + ctx.title() + "\"（#" + ctx.issueId() + "）。";
        if (state.get("skills") instanceof Map<?, ?> skills && !skills.isEmpty()) {
            base += "\n本 agent 绑定的技能（按技能约束执行）：";
            for (Map.Entry<?, ?> entry : skills.entrySet()) {
                base += "\n## " + entry.getKey() + "\n" + entry.getValue();
            }
        }
        return switch (stage) {
            case "plan" -> base + (state.get("feedback") == null ? ""
                    : "\n上一版方案被驳回，原因：" + state.get("feedback"))
                    + "\n请产出修复方案（含定位与修复思路），直接给方案正文。";
            case "spec" -> base + "\n已确认方案：\n" + state.get("plan")
                    + "\n请产出实现规格（Spec）。";
            case "tasks" -> base + "\n请把规格拆成可执行任务清单。";
            case "dev" -> base + "\n规格：" + state.get("spec") + "\n任务：" + state.get("tasks")
                    + (state.get("feedback") == null ? "" : "\n上一轮失败原因：" + state.get("feedback"))
                    + "\n请产出本轮代码改动。";
            case "test" -> base + "\n请产出测试/E2E 结果说明（通过/失败及原因）。";
            case "answer" -> base + "\n决策人追问：" + state.get("question") + "\n请基于已确认方案回答。";
            default -> base + "\n请继续。";
        };
    }

    @Override
    public String name() {
        return "pi";
    }
}
