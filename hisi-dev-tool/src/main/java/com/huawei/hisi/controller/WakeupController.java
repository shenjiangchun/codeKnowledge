package com.huawei.hisi.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.repository.WakeupRepository;
import com.huawei.hisi.service.ProjectAccessService;
import com.huawei.hisi.service.WakeupService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * issue 唤醒规则（v7.0 M2.5）：8 类条件 + 上限 32 条/issue。
 * 权限：自己负责的 issue 可维护规则（负责人/管理员不限）；绑定的 agent 须自己可见或为管理员。
 */
@RestController
@RequestMapping("/api/team/projects/{projectId}/issues/{issueId}/wakeups")
@RequiredArgsConstructor
public class WakeupController {

    private static final List<String> KINDS = List.of(
            WakeupService.KIND_TIME_ONCE, WakeupService.KIND_TIME_PERIODIC, WakeupService.KIND_COMMENT,
            WakeupService.KIND_FIELD_CHANGE, WakeupService.KIND_RUN_DONE, WakeupService.KIND_SUBTASKS_DONE,
            WakeupService.KIND_MR_CI, WakeupService.KIND_OTHER_ISSUE_STATUS, WakeupService.KIND_RAW_EVENT);

    private final WakeupService wakeupService;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final AgentRepository agentRepository;
    private final ProjectAccessService accessService;
    private final ObjectMapper objectMapper;

    /** 项目可见性裁决 + issue 归属校验，返回 null 表示通过。 */
    private ApiResponse<Void> gate(HttpServletRequest request, String projectId, Long issueId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                projectId);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<Void>builder().code(403).message("无权访问该项目").build();
        }
        if (issueRepository.findById(issueId).filter(i -> projectId.equals(i.projectId())).isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("issue 不存在").build();
        }
        return null;
    }

    private Long userIdOf(SecurityContext ctx) {
        if (ctx == null) {
            return null;
        }
        return userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
    }

    private boolean isLeadOrAdmin(SecurityContext ctx, String projectId, Long userId) {
        if (ctx != null && ctx.isAdmin()) {
            return true;
        }
        return userId != null && projectRepository.isLead(projectId, userId);
    }

    /** 「自己负责」= 指派给我，或未指派时由创建者负责。 */
    private boolean owns(TeamIssue issue, SecurityContext ctx, Long userId) {
        if (issue.assigneeId() != null && issue.assigneeId().equals(userId)) {
            return true;
        }
        return issue.assigneeId() == null && ctx != null
                && ctx.username() != null && ctx.username().equals(issue.reporter());
    }

    @GetMapping
    public ApiResponse<List<WakeupRepository.Wakeup>> list(HttpServletRequest request,
                                                           @PathVariable String projectId,
                                                           @PathVariable Long issueId) {
        ApiResponse<Void> gate = gate(request, projectId, issueId);
        if (gate != null) {
            return ApiResponse.<List<WakeupRepository.Wakeup>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(wakeupService.list(issueId));
    }

    @PostMapping
    public ApiResponse<WakeupRepository.Wakeup> create(HttpServletRequest request,
                                                       @PathVariable String projectId,
                                                       @PathVariable Long issueId,
                                                       @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId, issueId);
        if (gate != null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = issueRepository.findById(issueId).orElseThrow();
        if (!isLeadOrAdmin(ctx, projectId, userId) && !owns(issue, ctx, userId)) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(403)
                    .message("仅自己负责的 issue 可配置唤醒规则（负责人/管理员不限）").build();
        }
        String kind = str(body.get("kind"));
        if (kind == null || !KINDS.contains(kind)) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("kind 只允许 " + KINDS).build();
        }
        String condition = str(body.get("condition"));
        Map<String, Object> parsed = parseJson(condition);
        if (parsed == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message("condition 不是合法 JSON 对象").build();
        }
        if (WakeupService.KIND_TIME_ONCE.equals(kind) && parsed.get("at") == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("time_once 的 condition 必须含 at（Unix 秒）").build();
        }
        if (WakeupService.KIND_TIME_PERIODIC.equals(kind) && parsed.get("intervalSeconds") == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("time_periodic 的 condition 必须含 intervalSeconds").build();
        }
        Long agentId = toLong(body.get("agentId"));
        // 「留空 = 默认智能体」的承诺后端没有默认解析，触发时只能生成死任务（2026-12-16 角色复测实锤）：
        // 规则创建时就要求选一个智能体，不再留空
        if (agentId == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("必须选一个智能体：触发时才知道交给谁执行（本平台没有「默认智能体」）").build();
        }
        if (agentId != null) {
            Optional<AgentRepository.Agent> agent = agentRepository.findById(agentId);
            if (agent.isEmpty()) {
                return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message("agent 不存在").build();
            }
            // 绑定 agent 须自己可见（本人/同项目/全团队）或为管理员
            boolean visible = ctx != null && ctx.isAdmin();
            if (!visible && ctx != null && userId != null) {
                visible = agentRepository.listVisibleTo(ctx.username(), userId).stream()
                        .anyMatch(a -> a.id().equals(agentId));
            }
            if (!visible) {
                return ApiResponse.<WakeupRepository.Wakeup>builder().code(403)
                        .message("仅可绑定自己可见的 agent").build();
            }
        }
        try {
            return ApiResponse.success(wakeupService.create(issueId, kind,
                    condition == null ? "{}" : condition, str(body.get("instruction")), agentId));
        } catch (IllegalArgumentException e) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message(e.getMessage()).build();
        }
    }

    @DeleteMapping("/{wakeupId}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable String projectId,
                                    @PathVariable Long issueId, @PathVariable Long wakeupId) {
        ApiResponse<Void> gate = gate(request, projectId, issueId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = issueRepository.findById(issueId).orElseThrow();
        if (!isLeadOrAdmin(ctx, projectId, userId) && !owns(issue, ctx, userId)) {
            return ApiResponse.<Void>builder().code(403)
                    .message("仅自己负责的 issue 可维护唤醒规则（负责人/管理员不限）").build();
        }
        boolean removed = wakeupService.delete(issueId, wakeupId);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("规则不存在").build();
    }

    /** P2（2026-12-18）：编辑规则——之前只能删了重建。校验口径与 create 一致。 */
    @PutMapping("/{wakeupId}")
    public ApiResponse<WakeupRepository.Wakeup> update(HttpServletRequest request,
                                                       @PathVariable String projectId,
                                                       @PathVariable Long issueId,
                                                       @PathVariable Long wakeupId,
                                                       @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId, issueId);
        if (gate != null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Long userId = userIdOf(ctx);
        TeamIssue issue = issueRepository.findById(issueId).orElseThrow();
        if (!isLeadOrAdmin(ctx, projectId, userId) && !owns(issue, ctx, userId)) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(403)
                    .message("仅自己负责的 issue 可维护唤醒规则（负责人/管理员不限）").build();
        }
        String kind = str(body.get("kind"));
        if (kind == null || !KINDS.contains(kind)) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("kind 只允许 " + KINDS).build();
        }
        String condition = str(body.get("condition"));
        if (parseJson(condition) == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message("condition 不是合法 JSON 对象").build();
        }
        Long agentId = toLong(body.get("agentId"));
        if (agentId == null) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400)
                    .message("必须选一个智能体：触发时才知道交给谁执行（本平台没有「默认智能体」）").build();
        }
        if (agentRepository.findById(agentId).isEmpty()) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message("agent 不存在").build();
        }
        try {
            boolean ok = wakeupService.update(issueId, wakeupId, kind,
                    condition == null ? "{}" : condition, str(body.get("instruction")), agentId);
            if (!ok) {
                return ApiResponse.<WakeupRepository.Wakeup>builder().code(404).message("规则不存在").build();
            }
            return ApiResponse.success(wakeupService.list(issueId).stream()
                    .filter(w -> w.id().equals(wakeupId)).findFirst().orElse(null));
        } catch (IllegalArgumentException e) {
            return ApiResponse.<WakeupRepository.Wakeup>builder().code(400).message(e.getMessage()).build();
        }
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

    /** null 输入视为 {}；解析失败返回 null。 */
    private Map<String, Object> parseJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }
}
