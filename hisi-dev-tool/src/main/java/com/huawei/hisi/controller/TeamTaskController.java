package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队任务转录（v7.0 会话页补齐）：成员视角读任务消息流。
 * 权限：管理员全员；任务绑定 issue 时该项目 APPROVED 成员可读；无 issue 的任务仅管理员。
 */
@RestController
@RequestMapping("/api/team/tasks")
@RequiredArgsConstructor
public class TeamTaskController {

    private final RuntimeRepository runtimeRepository;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;

    @GetMapping("/{taskId}/messages")
    public ApiResponse<Map<String, Object>> messages(HttpServletRequest request, @PathVariable Long taskId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        RuntimeRepository.TaskRow task = runtimeRepository.findTaskById(taskId).orElse(null);
        if (task == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("任务不存在").build();
        }
        boolean admin = ctx.isAdmin();
        boolean allowed = admin;
        if (!admin && task.issueId() != null) {
            allowed = issueRepository.findById(task.issueId())
                    .flatMap(issue -> {
                        Long userId = userRepository.findByUsername(ctx.username())
                                .map(UserRepository.UserWithPassword::id).orElse(null);
                        if (userId == null) {
                            return java.util.Optional.of(false);
                        }
                        return java.util.Optional.of(projectRepository.findMember(issue.projectId(), userId)
                                .map(m -> ProjectRepository.STATUS_APPROVED.equals(m.status()))
                                .orElse(false));
                    }).orElse(false);
        }
        if (!allowed) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("无权查看该任务转录").build();
        }
        Map<String, Object> taskInfo = new LinkedHashMap<>();
        taskInfo.put("taskId", task.id());
        taskInfo.put("status", task.status());
        taskInfo.put("agentId", task.agentId());
        taskInfo.put("runtimeId", task.runtimeId());
        taskInfo.put("issueId", task.issueId());
        taskInfo.put("failureReason", task.failureReason() == null ? "" : task.failureReason());
        taskInfo.put("createdAt", task.createdAt());
        taskInfo.put("updatedAt", task.updatedAt());
        return ApiResponse.success(Map.of(
                "task", taskInfo,
                "messages", runtimeRepository.listMessages(taskId)));
    }

    /** 任务列表（会话页用）：本人相关 = 任务绑定 issue 属于我加入的项目，或管理员全员。 */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request,
                                                      @RequestParam(required = false) String status) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (RuntimeRepository.TaskRow task : runtimeRepository.listAllTasks()) {
            if (status != null && !status.isBlank() && !status.equals(task.status())) {
                continue;
            }
            boolean visible = ctx.isAdmin();
            if (!visible && task.issueId() != null) {
                visible = issueRepository.findById(task.issueId())
                        .map(issue -> userId != null && projectRepository.findMember(issue.projectId(), userId)
                                .map(m -> ProjectRepository.STATUS_APPROVED.equals(m.status()))
                                .orElse(false))
                        .orElse(false);
            }
            if (!visible) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("taskId", task.id());
            row.put("status", task.status());
            row.put("agentId", task.agentId());
            row.put("issueId", task.issueId());
            row.put("createdAt", task.createdAt());
            rows.add(row);
        }
        return ApiResponse.success(rows);
    }
}
