package com.huawei.hisi.piagent;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 子代理运行时（2026-12-22，Piora 内核借鉴 P2）：主代理（带子代理工具的流）经 MCP 工具
 * {@code subagent_launch / send / output / stop} 拆子任务。每个子代理是一个独立的 pi 会话：
 * 复用同一个启动原语（{@link PiFlowClient}），工作目录继承父会话（父会话启动时登记），
 * 清单是 {@code subagent-dev}——和开发流同样的读写/执行工具，但**不带子代理/计划工具**（嵌套委托禁掉）。
 * {@code subagent_send} 用同一个会话 ID 再跑一次 = 带着上一轮全部上下文继续（续跑，不重放）。
 *
 * <p>状态在内存里（按父会话隔离）；后台任务完成不了通知不回来，只能靠模型用 output(block) 轮询——
 * 子进程模型下做不了 Piora 那种「把完成消息注入父转录」，如实记录。结果截断 8000 字符，完整转录在
 * 子会话的 jsonl 里（agentDir/sessions/&lt;childSessionId&gt;）。
 */
@Slf4j
@Component
public class SubagentRuntime {

    /** 子代理清单：开发流工具（读写+执行+图谱+合入分析索引），不带子代理/计划/审批工具。 */
    public static final String FLOW = "subagent-dev";
    public static final int MAX_RESULT_CHARS = 8_000;

    private final PiFlowClient pi;

    public SubagentRuntime(PiFlowClient pi) {
        this.pi = pi;
    }

    /** 父会话 → 子任务表。会话结束即弃（状态不落库，如实说明）。 */
    private final Map<String, State> states = new ConcurrentHashMap<>();

    static final class State {
        final Map<String, Task> tasks = new ConcurrentHashMap<>();
        final AtomicLong seq = new AtomicLong();
        /** 父会话的工作目录（子代理全部继承它；父会话结束后 continue 还要用）。 */
        volatile Path workdir;
    }

    /** 一个子任务：agentId 是父会话内的句柄；childSessionId 是 pi 会话 ID（续跑时原样复用）。 */
    record Task(String agentId, String parentSessionId, String childSessionId, String description, String prompt,
                String status, String result, String error, long totalTokens, long totalToolUses, long startedAt,
                CompletableFuture<PiFlowClient.PiResult> future) {
    }

    /** 发起一个子代理：同步等结果（默认）或后台跑（马上返回 agentId，用 output(block=true) 等）。 */
    public Map<String, Object> launch(String parentSessionId, String description, String prompt, boolean background) {
        if (parentSessionId == null || parentSessionId.isBlank()) {
            return error("没有父会话标识");
        }
        State state = states.computeIfAbsent(parentSessionId, k -> new State());
        Path workdir = state.workdir;
        if (workdir == null) {
            workdir = pi.workdirOf(parentSessionId);
            state.workdir = workdir;
        }
        if (workdir == null) {
            return error("这个会话没有登记工作目录，不能拆子任务");
        }
        final Path childWorkdir = workdir;
        long n = state.seq.incrementAndGet();
        String agentId = "sa-" + n;
        String childSessionId = parentSessionId + "-sub-" + n;
        Task task = new Task(agentId, parentSessionId, childSessionId, description, prompt,
                "running", "", "", 0, 0, System.currentTimeMillis(), new CompletableFuture<>());
        state.tasks.put(agentId, task);

        if (background) {
            CompletableFuture.runAsync(() -> runChild(state, task, childWorkdir));
            return Map.of("agentId", agentId, "status", "running", "background", true,
                    "hint", "子代理已在后台启动。用 subagent_output(task_id=<agentId>, block=true) 等它的结果。");
        }
        runChild(state, task, workdir);
        return summaryOf(state, agentId);
    }

    /** 继续一个已结束的子代理：同一个会话 ID 再跑一次（pi 恢复原会话上下文，续跑不重放）。 */
    public Map<String, Object> continueTask(String parentSessionId, String agentId, String message) {
        Task task = taskOf(parentSessionId, agentId);
        if (task == null) {
            return error("没有这个子代理：" + agentId);
        }
        if ("running".equals(task.status())) {
            return error("这个子代理还在跑，先等它结束再继续");
        }
        Path workdir = task.parentSessionId() == null ? null : states.get(task.parentSessionId()).workdir;
        PiFlowClient.PiResult result = pi.run(FLOW, task.childSessionId(), workdir, null, null, message, null, () -> false);
        return applyResult(task.parentSessionId(), agentId, result);
    }

    /** 取结果；block=true 时等后台任务完成。 */
    public Map<String, Object> output(String parentSessionId, String agentId, boolean block) {
        Task task = taskOf(parentSessionId, agentId);
        if (task == null) {
            return error("没有这个子代理：" + agentId);
        }
        if ("running".equals(task.status()) && block) {
            try {
                PiFlowClient.PiResult result = task.future().get();
                applyResult(parentSessionId, agentId, result);
            } catch (Exception e) {
                return error("等子代理结果失败：" + e.getMessage());
            }
        }
        return summaryOf(states.get(parentSessionId), agentId);
    }

    /** 停止一个后台子代理。 */
    public Map<String, Object> stop(String parentSessionId, String agentId) {
        Task task = taskOf(parentSessionId, agentId);
        if (task == null) {
            return error("没有这个子代理：" + agentId);
        }
        if (!"running".equals(task.status())) {
            return summaryOf(states.get(parentSessionId), agentId);
        }
        task.future().cancel(true);
        State state = states.get(parentSessionId);
        Task stopped = new Task(task.agentId(), task.parentSessionId(), task.childSessionId(), task.description(),
                task.prompt(), "cancelled", "", "", task.totalTokens(), task.totalToolUses(), task.startedAt(), task.future());
        state.tasks.put(agentId, stopped);
        return summaryOf(state, agentId);
    }

    private void runChild(State state, Task task, Path workdir) {
        try {
            PiFlowClient.PiResult result = pi.run(FLOW, task.childSessionId(), workdir, null,
                    null, task.prompt(), null, () -> task.future().isCancelled());
            applyResult(task.parentSessionId(), task.agentId(), result);
            task.future().complete(result);
        } catch (Exception e) {
            State s = states.get(task.parentSessionId());
            if (s != null) {
                Task failed = new Task(task.agentId(), task.parentSessionId(), task.childSessionId(), task.description(),
                        task.prompt(), "failed", "", String.valueOf(e.getMessage()), 0, 0, task.startedAt(), task.future());
                s.tasks.put(task.agentId(), failed);
            }
            task.future().completeExceptionally(e);
        }
    }

    private Map<String, Object> applyResult(String parentSessionId, String agentId, PiFlowClient.PiResult result) {
        State state = states.get(parentSessionId);
        if (state == null) {
            return error("父会话已结束");
        }
        Task task = state.tasks.get(agentId);
        if (task == null) {
            return error("没有这个子代理：" + agentId);
        }
        String status = "cancelled".equals(result.stopReason()) || "aborted".equals(result.stopReason()) ? "cancelled"
                : (result.note() != null && result.finalText().isBlank() ? "failed" : "completed");
        String text = result.finalText() == null ? "" : result.finalText();
        String truncated = text.length() > MAX_RESULT_CHARS ? text.substring(0, MAX_RESULT_CHARS) + "\n[已截断：完整转录在子会话记录里]" : text;
        Task updated = new Task(task.agentId(), task.parentSessionId(), task.childSessionId(), task.description(),
                task.prompt(), status, truncated, result.note(), result.totalInputTokens() == null ? 0 : result.totalInputTokens(),
                task.totalToolUses(), task.startedAt(), task.future());
        state.tasks.put(agentId, updated);
        return summaryOf(state, agentId);
    }

    private Task taskOf(String parentSessionId, String agentId) {
        State state = parentSessionId == null ? null : states.get(parentSessionId);
        return state == null ? null : state.tasks.get(agentId);
    }

    private Map<String, Object> summaryOf(State state, String agentId) {
        if (state == null) {
            return error("父会话已结束");
        }
        Task task = state.tasks.get(agentId);
        if (task == null) {
            return error("没有这个子代理：" + agentId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("agentId", task.agentId());
        out.put("description", task.description());
        out.put("status", task.status());
        out.put("result", task.result());
        out.put("error", task.error());
        out.put("tokens", task.totalTokens());
        out.put("duration_ms", System.currentTimeMillis() - task.startedAt());
        if ("running".equals(task.status())) {
            out.put("hint", "子代理还在跑。用 subagent_output(task_id=" + task.agentId() + ", block=true) 等它的结果。");
        }
        return out;
    }

    /** 子代理列表（父会话内，供调试与界面展示）。 */
    public List<Map<String, Object>> list(String parentSessionId) {
        State state = parentSessionId == null ? null : states.get(parentSessionId);
        if (state == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Task task : state.tasks.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("agentId", task.agentId());
            row.put("description", task.description());
            row.put("status", task.status());
            out.add(row);
        }
        return out;
    }

    private static Map<String, Object> error(String message) {
        return Map.of("success", false, "error", message);
    }
}
