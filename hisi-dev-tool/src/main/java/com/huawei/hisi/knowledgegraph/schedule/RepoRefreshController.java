package com.huawei.hisi.knowledgegraph.schedule;

import com.huawei.hisi.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 仓库刷新调度的手动入口（2026-12-29 收编远端自研调度器）：
 * POST /api/repo-kg-refresh/trigger 手动触发一轮（异步、防重入）；
 * GET  /api/repo-kg-refresh/status   最近一轮结果与进行中状态。
 * 登录即可用（只读状态 + 触发入队，实际重活走 KG 队列，安全边界由队列与拦截器保证）。
 */
@RestController
@RequestMapping("/api/repo-kg-refresh")
@RequiredArgsConstructor
public class RepoRefreshController {

    private final RepoRefreshScheduler scheduler;

    @PostMapping("/trigger")
    public ApiResponse<Map<String, Object>> trigger(HttpServletRequest request) {
        boolean triggered = scheduler.triggerAsync();
        if (!triggered) {
            return ApiResponse.error(409, "一轮刷新正在进行中，请稍后再试");
        }
        return ApiResponse.success(Map.of("triggered", true, "message", "已触发：拉取全部 CLONED 仓库并逐仓入队增量刷新"));
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", scheduler.isRunning());
        RepoRefreshScheduler.RunSummary last = scheduler.lastRun();
        if (last == null) {
            out.put("lastRun", null);
            return ApiResponse.success(out);
        }
        out.put("lastRun", Map.of(
                "startedAt", last.startedAt().toString(),
                "finishedAt", last.finishedAt().toString(),
                "total", last.total(),
                "pulled", last.pulled(),
                "noChange", last.noChange(),
                "noCheckpoint", last.noCheckpoint(),
                "pullFailed", last.pullFailed(),
                "refreshFailed", last.refreshFailed(),
                "outcomes", last.outcomes().stream()
                        .map(o -> Map.of("path", o.path(), "status", o.status(), "detail", o.detail()))
                        .toList()));
        return ApiResponse.success(out);
    }
}
