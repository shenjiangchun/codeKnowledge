package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.NotificationService;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目注册表（v6.0 team-platform）：稳定 projectId 与服务器本地路径解耦。
 * 与旧 /api/projects（克隆/扫描）并存，本控制器是团队平台的注册表语义。
 *
 * <p>权限口径（v7.0 M1）：项目 CRUD 由 ADMIN 闸 + 控制器按 ADMIN/LEAD 裁决；
 * 读接口登录可见后按可见性过滤（PRIVATE 仅成员，TEAM 全体登录成员）；
 * 成员任命/移除由 ADMIN 或该项目 LEAD 裁决；成员可自行申请入项目（PENDING，待负责人审批）。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team/projects")
@RequiredArgsConstructor
public class ProjectRegistryController {

    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectAccessService accessService;
    private final NotificationService notificationService;
    private final com.huawei.hisi.service.TeamProjectRepositoryService teamProjectRepositoryService;

    public record CreateProjectRequest(String name, String codehubUrl, String canonicalRoot,
                                       String gitBranchDefault, String visibility) {
    }

    public record UpdateProjectRequest(String name, String codehubUrl, String canonicalRoot,
                                       String gitBranchDefault, String visibility) {
    }

    public record MemberRequest(Long userId, String role) {
    }

    @PostMapping
    public ApiResponse<Project> create(HttpServletRequest request, @RequestBody CreateProjectRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            return ApiResponse.<Project>builder().code(400).message("项目名称不能为空").build();
        }
        String visibility = normalizeVisibility(req.visibility());
        if (visibility == null) {
            return ApiResponse.<Project>builder().code(400).message("visibility 只允许 PRIVATE 或 TEAM").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Project project = new Project(UUID.randomUUID().toString(), req.name().trim(), req.codehubUrl(),
                req.canonicalRoot(),
                req.gitBranchDefault() == null || req.gitBranchDefault().isBlank()
                        ? "master" : req.gitBranchDefault().trim(),
                ctx != null ? ctx.username() : null,
                null, null, visibility);
        projectRepository.insert(project);
        // v8：创建时即补齐仓库行（含 repo_id），不等下次启动回填
        if (req.canonicalRoot() != null && !req.canonicalRoot().isBlank()) {
            teamProjectRepositoryService.ensureRepositoryRow(project.id(), project.name(), req.canonicalRoot(),
                    req.codehubUrl(), project.gitBranchDefault(), true);
        }
        // 创建者自动成为项目负责人（v7.0 体验补全）：否则私有项目连创建者自己都看不到、也建不了单，
        // 还得再手动把自己任命一遍
        if (ctx != null && ctx.username() != null) {
            userRepository.findByUsername(ctx.username()).ifPresent(u ->
                    projectRepository.upsertMember(project.id(), u.id(), ProjectRepository.ROLE_LEAD));
        }
        teamProjectRepositoryService.refreshIdentityRegistry();
        log.info("[TeamProject] 项目已创建 id={} name={} by={} visibility={}",
                project.id(), project.name(), project.createdBy(), visibility);
        return ApiResponse.success(projectRepository.findById(project.id()).orElse(project));
    }

    /** 项目列表按可见性过滤：ADMIN 全部；成员（APPROVED）可及 + TEAM 可见性可及（v7.0 M1）。 */
    @GetMapping
    public ApiResponse<List<Project>> list(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx != null && ctx.isAdmin()) {
            return ApiResponse.success(projectRepository.findAll());
        }
        Long userId = ctx == null ? null : userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.success(List.of());
        }
        return ApiResponse.success(projectRepository.findAllVisibleTo(userId));
    }

    /**
     * 项目目录（申请加入用）：登录成员能看到平台上全部项目的最小信息（id/名称/可见性/我的身份）。
     * 私密项目只露名字，代码位置等细节仍按 {@link #list} 的可见性过滤——新成员找得到私有项目去申请，
     * 但看不到里面的内容（2026-12-16 角色复测：私有项目对非成员完全不可见，申请入口成了死路）。
     */
    @GetMapping("/discover")
    public ApiResponse<List<Map<String, Object>>> discover(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.success(List.of());
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.success(List.of());
        }
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Project p : projectRepository.findAll()) {
            ProjectMember m = projectRepository.findMember(p.id(), userId).orElse(null);
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", p.id());
            row.put("name", p.name());
            row.put("visibility", p.visibility());
            row.put("myStatus", m == null ? null : m.status());
            row.put("myRole", m == null ? null : m.role());
            out.add(row);
        }
        return ApiResponse.success(out);
    }

    @GetMapping("/{id}")
    public ApiResponse<Project> detail(HttpServletRequest request, @PathVariable String id) {        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                id);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<Project>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<Project>builder().code(403).message("无权访问该项目").build();
        }
        return ApiResponse.success(grant.project());
    }

    @PutMapping("/{id}")
    public ApiResponse<Project> update(HttpServletRequest request, @PathVariable String id,
                                       @RequestBody UpdateProjectRequest req) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<Project>builder().code(404).message("项目不存在").build();
        }
        if (req == null || req.name() == null || req.name().isBlank()) {
            return ApiResponse.<Project>builder().code(400).message("项目名称不能为空").build();
        }
        if (!canManage(request, id)) {
            return ApiResponse.<Project>builder().code(403).message("仅管理员或该项目负责人可修改项目").build();
        }
        String visibility = normalizeVisibility(req.visibility());
        if (visibility == null) {
            return ApiResponse.<Project>builder().code(400).message("visibility 只允许 PRIVATE 或 TEAM").build();
        }
        // hiapm 多仓团队方案（2026-12-22）兼容规则：关系表非空（多仓）时旧单仓字段只许改名称/可见性，
        // 仓库字段变更引导走仓库 API；关系表为空时按旧行为更新（启动迁移会把旧字段回填成兼容主仓）
        Project current = projectRepository.findById(id).orElse(null);
        boolean repoFieldChanged = current != null
                && (!java.util.Objects.equals(current.canonicalRoot(), req.canonicalRoot())
                    || !java.util.Objects.equals(current.gitBranchDefault(),
                        req.gitBranchDefault() == null || req.gitBranchDefault().isBlank()
                                ? "master" : req.gitBranchDefault().trim()));
        if (repoFieldChanged && teamProjectRepositoryService.listRepositories(id).size() > 1) {
            return ApiResponse.<Project>builder().code(409)
                    .message("这个团队有多个代码仓库：仓库字段请用仓库管理接口（GET/POST /api/team/projects/" + id + "/repositories）修改").build();
        }
        String nextBranch = req.gitBranchDefault() == null || req.gitBranchDefault().isBlank()
                ? "master" : req.gitBranchDefault().trim();
        projectRepository.update(id, req.name().trim(), req.codehubUrl(), req.canonicalRoot(),
                nextBranch, visibility);
        if (repoFieldChanged) {
            teamProjectRepositoryService.applyLegacyRootChange(id, req.name().trim(), req.canonicalRoot(),
                    req.codehubUrl(), nextBranch);
        }
        teamProjectRepositoryService.refreshIdentityRegistry();
        log.info("[TeamProject] 项目已更新 id={}", id);
        return ApiResponse.success(projectRepository.findById(id).orElse(null));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable String id) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        if (!canManage(request, id)) {
            return ApiResponse.<Void>builder().code(403).message("仅管理员或该项目负责人可删除项目").build();
        }
        projectRepository.delete(id);
        teamProjectRepositoryService.refreshIdentityRegistry();
        log.info("[TeamProject] 项目已删除 id={}", id);
        return ApiResponse.success(null);
    }

    /** 成员列表：PRIVATE 项目仅成员（含负责人/管理员）可见；TEAM 项目全体登录成员可见。 */
    @GetMapping("/{id}/members")
    public ApiResponse<List<ProjectMember>> members(HttpServletRequest request, @PathVariable String id) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                id);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<List<ProjectMember>>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<List<ProjectMember>>builder().code(403).message("无权访问该项目").build();
        }
        return ApiResponse.success(projectRepository.listMembers(id));
    }

    /** 成员自行申请入项目：落 PENDING，待负责人/管理员任命即转 APPROVED（v7.0 M1 负责人审批）。 */
    @PostMapping("/{id}/apply")
    public ApiResponse<String> apply(HttpServletRequest request, @PathVariable String id) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<String>builder().code(404).message("项目不存在").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<String>builder().code(401).message("请先登录").build();
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.<String>builder().code(401).message("请先登录").build();
        }
        if (projectRepository.findMember(id, userId).isPresent()) {
            return ApiResponse.<String>builder().code(409).message("已是项目成员或已提交申请").build();
        }
        projectRepository.applyMember(id, userId);
        log.info("[TeamProject] 成员申请入项目 project={} user={}", id, userId);
        // 通知负责人/管理员：没有人知道有申请，申请就是黑箱（2026-12-16 角色复测发现）
        String projectName = projectRepository.findById(id).map(Project::name).orElse(id);
        String applicant = ctx.username() == null ? "有人" : ctx.username();
        notificationService.notifyDecisionMakers(id, NotificationService.TYPE_PROJECT_REQUEST, null, null,
                applicant + " 申请加入项目「" + projectName + "」，请在团队项目页的成员管理里审批");
        return ApiResponse.success("PENDING");
    }

    /** 调用者在该项目中的成员身份（非成员 → null；前端据此决定是否展示「申请加入」）。 */
    @GetMapping("/{id}/me")
    public ApiResponse<ProjectMember> myMembership(HttpServletRequest request, @PathVariable String id) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.success(null);
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.success(null);
        }
        return ApiResponse.success(projectRepository.findMember(id, userId).orElse(null));
    }

    /** 调用者在所有项目里的成员身份（v7.0 体验补全）：项目列表页用一次请求带回「我的身份」。 */
    @GetMapping("/memberships")
    public ApiResponse<List<ProjectMember>> myMemberships(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.success(List.of());
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return ApiResponse.success(List.of());
        }
        return ApiResponse.success(projectRepository.listMembershipsOf(userId));
    }

    /** 任命/调整项目成员（ADMIN 或该项目 LEAD）。重复任命覆盖角色，申请即审批通过。 */
    @PostMapping("/{id}/members")
    public ApiResponse<ProjectMember> addMember(HttpServletRequest request, @PathVariable String id,
                                                @RequestBody MemberRequest req) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<ProjectMember>builder().code(404).message("项目不存在").build();
        }
        if (req == null || req.userId() == null) {
            return ApiResponse.<ProjectMember>builder().code(400).message("userId 不能为空").build();
        }
        String role = normalizeRole(req.role());
        if (role == null) {
            return ApiResponse.<ProjectMember>builder().code(400).message("role 只允许 LEAD 或 MEMBER").build();
        }
        if (!canManage(request, id)) {
            return ApiResponse.<ProjectMember>builder().code(403).message("仅管理员或该项目负责人可管理成员").build();
        }
        if (!userRepository.existsById(req.userId())) {
            return ApiResponse.<ProjectMember>builder().code(400).message("用户不存在").build();
        }
        boolean wasPending = projectRepository.findMember(id, req.userId())
                .map(m -> "PENDING".equals(m.status())).orElse(false);
        projectRepository.upsertMember(id, req.userId(), role);
        log.info("[TeamProject] 成员已任命 project={} user={} role={}", id, req.userId(), role);
        if (wasPending) {
            String projectName = projectRepository.findById(id).map(Project::name).orElse(id);
            notificationService.notify(req.userId(), NotificationService.TYPE_JOIN_APPROVED, null, null,
                    "你申请加入的项目「" + projectName + "」已通过，现在可以在顶栏切换过去", id);
        }
        return ApiResponse.success(projectRepository.findMember(id, req.userId()).orElse(null));
    }

    @DeleteMapping("/{id}/members/{userId}")
    public ApiResponse<Void> removeMember(HttpServletRequest request, @PathVariable String id,
                                          @PathVariable Long userId) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        if (!canManage(request, id)) {
            return ApiResponse.<Void>builder().code(403).message("仅管理员或该项目负责人可管理成员").build();
        }
        boolean wasPending = projectRepository.findMember(id, userId)
                .map(m -> "PENDING".equals(m.status())).orElse(false);
        boolean removed = projectRepository.removeMember(id, userId);
        log.info("[TeamProject] 成员已移除 project={} user={} removed={}", id, userId, removed);
        if (removed && wasPending) {
            String projectName = projectRepository.findById(id).map(Project::name).orElse(id);
            notificationService.notify(userId, NotificationService.TYPE_JOIN_REJECTED, null, null,
                    "你申请加入的项目「" + projectName + "」未通过，如有疑问请联系项目负责人", id);
        }
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("该用户不是项目成员").build();
    }

    private String normalizeVisibility(String raw) {
        if (raw == null || raw.isBlank()) {
            return ProjectRepository.VISIBILITY_PRIVATE;
        }
        String upper = raw.trim().toUpperCase();
        return (ProjectRepository.VISIBILITY_PRIVATE.equals(upper) || ProjectRepository.VISIBILITY_TEAM.equals(upper))
                ? upper : null;
    }

    private String normalizeRole(String raw) {
        if (raw == null) {
            return ProjectRepository.ROLE_MEMBER;
        }
        String upper = raw.trim().toUpperCase();
        return (ProjectRepository.ROLE_LEAD.equals(upper) || ProjectRepository.ROLE_MEMBER.equals(upper))
                ? upper : null;
    }

    /** ADMIN 直接放行；否则要求调用者是该项目 LEAD。 */
    private boolean canManage(HttpServletRequest request, String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return false;
        }
        if (ctx.isAdmin()) {
            return true;
        }
        return userRepository.findByUsername(ctx.username())
                .map(u -> projectRepository.isLead(projectId, u.id()))
                .orElse(false);
    }
}
