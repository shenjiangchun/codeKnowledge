package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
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
import java.util.UUID;

/**
 * 项目注册表（v6.0 team-platform）：稳定 projectId 与服务器本地路径解耦。
 * 与旧 /api/projects（克隆/扫描）并存，本控制器是团队平台的注册表语义。
 *
 * <p>权限口径：项目 CRUD（建/改/删）走 AdminOnlyInterceptor 的 ADMIN 闸；
 * 成员任命/移除由 ADMIN 或该项目 LEAD 裁决（拦截器对 /api/team/projects/*&#47;members
 * 写操作放行登录态，裁决在本控制器）。读接口登录可见由 T1.4 权限闸统一收紧。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team/projects")
@RequiredArgsConstructor
public class ProjectRegistryController {

    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;

    public record CreateProjectRequest(String name, String codehubUrl, String canonicalRoot,
                                       String gitBranchDefault) {
    }

    public record UpdateProjectRequest(String name, String codehubUrl, String canonicalRoot,
                                       String gitBranchDefault) {
    }

    public record MemberRequest(Long userId, String role) {
    }

    @PostMapping
    public ApiResponse<Project> create(HttpServletRequest request, @RequestBody CreateProjectRequest req) {
        if (req == null || req.name() == null || req.name().isBlank()) {
            return ApiResponse.<Project>builder().code(400).message("项目名称不能为空").build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        Project project = new Project(UUID.randomUUID().toString(), req.name().trim(), req.codehubUrl(),
                req.canonicalRoot(),
                req.gitBranchDefault() == null || req.gitBranchDefault().isBlank()
                        ? "master" : req.gitBranchDefault().trim(),
                ctx != null ? ctx.username() : null,
                null, null);
        projectRepository.insert(project);
        log.info("[TeamProject] 项目已创建 id={} name={} by={}", project.id(), project.name(), project.createdBy());
        return ApiResponse.success(projectRepository.findById(project.id()).orElse(project));
    }

    @GetMapping
    public ApiResponse<List<Project>> list() {
        return ApiResponse.success(projectRepository.findAll());
    }

    @GetMapping("/{id}")
    public ApiResponse<Project> detail(@PathVariable String id) {
        return projectRepository.findById(id)
                .map(ApiResponse::success)
                .orElseGet(() -> ApiResponse.<Project>builder().code(404).message("项目不存在").build());
    }

    @PutMapping("/{id}")
    public ApiResponse<Project> update(@PathVariable String id, @RequestBody UpdateProjectRequest req) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<Project>builder().code(404).message("项目不存在").build();
        }
        if (req == null || req.name() == null || req.name().isBlank()) {
            return ApiResponse.<Project>builder().code(400).message("项目名称不能为空").build();
        }
        projectRepository.update(id, req.name().trim(), req.codehubUrl(), req.canonicalRoot(),
                req.gitBranchDefault() == null || req.gitBranchDefault().isBlank()
                        ? "master" : req.gitBranchDefault().trim());
        log.info("[TeamProject] 项目已更新 id={}", id);
        return ApiResponse.success(projectRepository.findById(id).orElse(null));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        projectRepository.delete(id);
        log.info("[TeamProject] 项目已删除 id={}", id);
        return ApiResponse.success(null);
    }

    @GetMapping("/{id}/members")
    public ApiResponse<List<ProjectMember>> members(@PathVariable String id) {
        if (!projectRepository.exists(id)) {
            return ApiResponse.<List<ProjectMember>>builder().code(404).message("项目不存在").build();
        }
        return ApiResponse.success(projectRepository.listMembers(id));
    }

    /** 任命/调整项目成员（ADMIN 或该项目 LEAD）。重复任命覆盖角色。 */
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
        projectRepository.upsertMember(id, req.userId(), role);
        log.info("[TeamProject] 成员已任命 project={} user={} role={}", id, req.userId(), role);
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
        boolean removed = projectRepository.removeMember(id, userId);
        log.info("[TeamProject] 成员已移除 project={} user={} removed={}", id, userId, removed);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("该用户不是项目成员").build();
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
