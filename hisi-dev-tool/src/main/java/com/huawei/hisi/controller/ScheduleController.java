package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ScheduleRepository;
import com.huawei.hisi.service.ScheduleService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 平台级定时自动化（v7.0 M2.5）：一次性/周期触发任务（分析/建图/修复）。
 * 写操作（建/暂停/恢复/删除）仅管理员（AdminOnlyInterceptor 兜底）；列表与执行记录登录可见。
 */
@RestController
@RequestMapping("/api/team/schedules")
@RequiredArgsConstructor
public class ScheduleController {

    private final ScheduleService scheduleService;
    private final AgentRepository agentRepository;
    private final IssueRepository issueRepository;

    @GetMapping
    public ApiResponse<List<ScheduleRepository.Schedule>> list() {
        return ApiResponse.success(scheduleService.list());
    }

    @GetMapping("/{id}/runs")
    public ApiResponse<List<ScheduleRepository.ScheduleRun>> runs(@PathVariable Long id) {
        boolean scheduleExists = scheduleService.list().stream().anyMatch(s -> s.id().equals(id));
        List<ScheduleRepository.ScheduleRun> runs = scheduleService.runs(id);
        // 删除后执行记录保留可查：仅当定时任务与记录都不存在时才 404
        if (!scheduleExists && runs.isEmpty()) {
            return ApiResponse.<List<ScheduleRepository.ScheduleRun>>builder().code(404).message("定时任务不存在").build();
        }
        return ApiResponse.success(runs);
    }

    @PostMapping
    public ApiResponse<ScheduleRepository.Schedule> create(@RequestBody Map<String, Object> body) {
        Long agentId = toLong(body.get("agentId"));
        if (agentId != null && agentRepository.findById(agentId).isEmpty()) {
            return ApiResponse.<ScheduleRepository.Schedule>builder().code(400).message("agent 不存在").build();
        }
        Long issueId = toLong(body.get("issueId"));
        if (issueId != null && issueRepository.findById(issueId).isEmpty()) {
            return ApiResponse.<ScheduleRepository.Schedule>builder().code(400).message("issue 不存在").build();
        }
        try {
            return ApiResponse.success(scheduleService.create(str(body.get("name")),
                    str(body.get("workKind")), str(body.get("triggerKind")),
                    str(body.get("condition")), agentId, issueId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.<ScheduleRepository.Schedule>builder().code(400).message(e.getMessage()).build();
        }
    }

    @PostMapping("/{id}/pause")
    public ApiResponse<Void> pause(@PathVariable Long id) {
        return scheduleService.pause(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("定时任务不存在").build();
    }

    @PostMapping("/{id}/resume")
    public ApiResponse<Void> resume(@PathVariable Long id) {
        return scheduleService.resume(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("定时任务不存在").build();
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        return scheduleService.delete(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("定时任务不存在").build();
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private Long toLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s && s.matches("\\d+")) {
            return Long.parseLong(s);
        }
        return null;
    }
}
