package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.SquadRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 小队（v7.0 M5.3）：项目内组织单元——建/改/解散（解散回落 issue 归属）、成员增删、
 * issue 归属与按小队过滤。写操作限项目负责人/管理员（成员读登录可见）。
 */
@RestController
@RequestMapping("/api/team/projects/{projectId}/squads")
@RequiredArgsConstructor
public class SquadController {

    private final SquadRepository squadRepository;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectAccessService accessService;

    private ApiResponse<Void> gate(HttpServletRequest request, String projectId) {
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

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request,
                                                       @PathVariable String projectId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<Map<String, Object>>>builder()
                    .code(gate.getCode()).message(gate.getMessage()).build();
        }
        // 成员/负责人姓名一次批量回填（v7.0 体验补全：页面不再只显示一串用户 id）；memberIds 保留给旧调用方
        List<Map<String, Object>> squadRows = new java.util.ArrayList<>();
        java.util.Set<Long> userIds = new java.util.HashSet<>();
        for (SquadRepository.Squad s : squadRepository.listByProject(projectId)) {
            List<Long> ids = squadRepository.listMemberIds(s.id());
            userIds.addAll(ids);
            if (s.leadId() != null) {
                userIds.add(s.leadId());
            }
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", s.id());
            row.put("name", s.name());
            row.put("leadId", s.leadId());
            row.put("memberIds", ids);
            squadRows.add(row);
        }
        Map<Long, String> names = new java.util.HashMap<>();
        for (com.huawei.hisi.model.User u : userRepository.findUsernamesByIds(userIds)) {
            names.put(u.id(), u.username());
        }
        // 姓名（2026-12-15）：有就一并给出，页面优先显示姓名；username 等原字段含义不变
        Map<String, String> displayNames = userRepository.displayNamesByIds(userIds);
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (Map<String, Object> row : squadRows) {
            Object leadId = row.get("leadId");
            row.put("leadName", leadId == null ? null : names.get(((Number) leadId).longValue()));
            row.put("leadDisplayName", leadId == null ? ""
                    : displayNames.getOrDefault(String.valueOf(((Number) leadId).longValue()), ""));
            List<Map<String, Object>> members = new java.util.ArrayList<>();
            for (Object id : (List<?>) row.get("memberIds")) {
                Map<String, Object> member = new java.util.LinkedHashMap<>();
                member.put("id", String.valueOf(id));
                member.put("username", names.getOrDefault(((Number) id).longValue(), "用户" + id));
                member.put("displayName", displayNames.getOrDefault(String.valueOf(id), ""));
                members.add(member);
            }
            row.put("members", members);
            rows.add(row);
        }
        return ApiResponse.success(rows);
    }

    @PostMapping
    public ApiResponse<SquadRepository.Squad> create(HttpServletRequest request, @PathVariable String projectId,
                                                     @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<SquadRepository.Squad>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<SquadRepository.Squad>builder().code(403).message("仅项目负责人/管理员可建小队").build();
        }
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<SquadRepository.Squad>builder().code(400).message("小队名不能为空").build();
        }
        try {
            return ApiResponse.success(squadRepository.create(projectId, name.trim(), toLong(body.get("leadId"))));
        } catch (Exception e) {
            return ApiResponse.<SquadRepository.Squad>builder().code(409).message("小队名已存在").build();
        }
    }

    @PutMapping("/{id}")
    public ApiResponse<SquadRepository.Squad> update(HttpServletRequest request, @PathVariable String projectId,
                                                     @PathVariable Long id, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<SquadRepository.Squad>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<SquadRepository.Squad>builder().code(403).message("仅项目负责人/管理员可改小队").build();
        }
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        boolean ok = squadRepository.update(id, name == null ? null : name.trim(), toLong(body.get("leadId")));
        return ok ? ApiResponse.success(squadRepository.findById(id).orElseThrow())
                : ApiResponse.<SquadRepository.Squad>builder().code(404).message("小队不存在").build();
    }

    /** 解散：成员清空 + issue 归属回落 + 小队删除。 */
    @DeleteMapping("/{id}")
    public ApiResponse<Void> dissolve(HttpServletRequest request, @PathVariable String projectId,
                                      @PathVariable Long id) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("仅项目负责人/管理员可解散小队").build();
        }
        return squadRepository.dissolve(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("小队不存在").build();
    }

    @PostMapping("/{id}/members")
    public ApiResponse<Void> addMember(HttpServletRequest request, @PathVariable String projectId,
                                       @PathVariable Long id, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("仅项目负责人/管理员可维护小队成员").build();
        }
        Long userId = toLong(body.get("userId"));
        if (userId == null || !userRepository.existsById(userId)) {
            return ApiResponse.<Void>builder().code(400).message("用户不存在").build();
        }
        squadRepository.addMember(id, userId);
        return ApiResponse.success(null);
    }

    @DeleteMapping("/{id}/members/{userId}")
    public ApiResponse<Void> removeMember(HttpServletRequest request, @PathVariable String projectId,
                                          @PathVariable Long id, @PathVariable Long userId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("仅项目负责人/管理员可维护小队成员").build();
        }
        squadRepository.removeMember(id, userId);
        return ApiResponse.success(null);
    }

    /** 小队 issue 归属（负责人/管理员）。 */
    @PostMapping("/{id}/issues")
    public ApiResponse<Void> assignIssue(HttpServletRequest request, @PathVariable String projectId,
                                         @PathVariable Long id, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isLeadOrAdmin(ctx, projectId, userIdOf(ctx))) {
            return ApiResponse.<Void>builder().code(403).message("仅项目负责人/管理员可分配 issue 到小队").build();
        }
        Long issueId = toLong(body.get("issueId"));
        Optional<TeamIssue> issue = issueId == null ? Optional.empty() : issueRepository.findById(issueId);
        if (issue.isEmpty() || !projectId.equals(issue.get().projectId())) {
            return ApiResponse.<Void>builder().code(400).message("issue 不存在或不属于该项目").build();
        }
        if (squadRepository.findById(id).isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("小队不存在").build();
        }
        squadRepository.assignIssue(issueId, id);
        return ApiResponse.success(null);
    }

    /** 按小队过滤的 issue 列表。 */
    @GetMapping("/{id}/issues")
    public ApiResponse<List<TeamIssue>> issues(HttpServletRequest request, @PathVariable String projectId,
                                               @PathVariable Long id) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<TeamIssue>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(
                issueRepository.listByProject(projectId, null, null, null, null, null, null, id));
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
