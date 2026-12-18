package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.ProjectRequestRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.NotificationService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 申请建团队项目（2026-12-15）：建项目仅限管理员，普通成员以前连申请的地方都没有。这里给一个入口。
 * 提申请登录即可（拦截器白名单），会通知全体管理员；查看与审批仅管理员（审批走 ADMIN 闸，控制器再核一次）。
 * 通过时管理员照着申请建好项目、把 projectId 带回来：申请人自动成为那个项目的负责人。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/projects/requests")
@RequiredArgsConstructor
public class ProjectRequestController {

    public record CreateRequest(String name, String reason) {
    }

    public record DecideRequest(String action, String comment, String projectId) {
    }

    private final ProjectRequestRepository requestRepository;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final NotificationService notificationService;

    @PostMapping
    public ApiResponse<Map<String, Object>> create(HttpServletRequest request, @RequestBody CreateRequest body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        String name = body == null || body.name() == null ? "" : body.name().trim();
        if (name.isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("项目名称不能为空").build();
        }
        if (name.length() > 100) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("项目名称不能超过 100 个字").build();
        }
        Long userId = userRepository.findByUsername(ctx.username()).map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (requestRepository.hasPending(name, userId)) {
            return ApiResponse.<Map<String, Object>>builder().code(409)
                    .message("你已经就这个项目名提过申请，正在等管理员处理").build();
        }
        ProjectRequestRepository.ProjectRequest created = requestRepository.create(name, reason, userId);
        String text = ctx.username() + " 申请建团队项目「" + name + "」" + (reason.isEmpty() ? "" : "：" + reason);
        for (User admin : userRepository.findAll()) {
            if ("ADMIN".equals(admin.role())) {
                notificationService.notify(admin.id(), NotificationService.TYPE_PROJECT_REQUEST, null, null, text, null);
            }
        }
        log.info("[TeamProject] 申请建项目 id={} name={} by={}", created.id(), name, ctx.username());
        return ApiResponse.success(view(created));
    }

    /** 申请列表：管理员看全部（可按状态筛），成员只看自己提的。 */
    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request,
                                                      @RequestParam(required = false) String status) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(401).message("请先登录").build();
        }
        Long userId = userRepository.findByUsername(ctx.username()).map(UserRepository.UserWithPassword::id).orElse(null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProjectRequestRepository.ProjectRequest row : requestRepository.list(status, ctx.isAdmin() ? null : userId)) {
            out.add(view(row));
        }
        return ApiResponse.success(out);
    }

    /** 审批：approve（可带上已建好的 projectId，申请人随之成为项目负责人）/ reject（可填理由）。 */
    @PostMapping("/{id}/decide")
    public ApiResponse<Map<String, Object>> decide(HttpServletRequest request, @PathVariable Long id,
                                                   @RequestBody DecideRequest body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        if (!ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("只有管理员可以审批建项目的申请").build();
        }
        String action = body == null ? null : body.action();
        boolean approve = "approve".equals(action);
        if (!approve && !"reject".equals(action)) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("action 只允许 approve 或 reject").build();
        }
        ProjectRequestRepository.ProjectRequest found = requestRepository.findById(id).orElse(null);
        if (found == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("申请不存在").build();
        }
        String comment = body.comment() == null ? "" : body.comment().trim();
        if (!approve && comment.isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("拒绝时请写一下原因，申请人好知道怎么改").build();
        }
        String projectId = body.projectId() == null || body.projectId().isBlank() ? null : body.projectId().trim();
        if (approve && projectId != null && !projectRepository.exists(projectId)) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("projectId 对应的项目不存在").build();
        }
        if (!requestRepository.decide(id, approve ? ProjectRequestRepository.STATUS_APPROVED
                : ProjectRequestRepository.STATUS_REJECTED, ctx.username(), comment)) {
            return ApiResponse.<Map<String, Object>>builder().code(409).message("这条申请已经处理过了").build();
        }
        if (approve && projectId != null) {
            requestRepository.attachProject(id, projectId);
            projectRepository.upsertMember(projectId, found.requesterId(), ProjectRepository.ROLE_LEAD);
        }
        String result = approve ? "已通过" + (projectId == null ? "" : "，你已是该项目「" + found.projectName() + "」的负责人")
                : "未通过";
        notificationService.notify(found.requesterId(), NotificationService.TYPE_PROJECT_REQUEST, null, null,
                "你申请建团队项目「" + found.projectName() + "」" + result + (comment.isEmpty() ? "" : "：" + comment), projectId);
        return ApiResponse.success(view(requestRepository.findById(id).orElse(found)));
    }

    private Map<String, Object> view(ProjectRequestRepository.ProjectRequest row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", row.id());
        out.put("name", row.projectName());
        out.put("reason", row.reason() == null ? "" : row.reason());
        out.put("status", row.status());
        out.put("requesterId", row.requesterId());
        out.put("requesterName", userRepository.findUsernamesByIds(List.of(row.requesterId())).stream()
                .map(User::username).findFirst().orElse(""));
        out.put("decidedBy", row.decidedBy());
        out.put("decidedAt", row.decidedAt());
        out.put("comment", row.comment() == null ? "" : row.comment());
        out.put("projectId", row.projectId());
        out.put("createdAt", row.createdAt());
        return out;
    }
}
