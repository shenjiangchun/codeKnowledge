package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.TeamProjectRepositoryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 团队代码仓库管理（2026-12-22，hiapm 多仓聚合项目组建团队方案）：
 * 查询沿用团队读权限；增删改/设主仓/聚合同步仅 ADMIN 或该项目 LEAD。
 * 旧 PUT /api/team/projects/{id} 的单仓字段规则见 {@link ProjectRegistryController}（方案 §8.3 兼容规则）。
 */
@RestController
@RequestMapping("/api/team/projects")
public class TeamProjectRepositoryController {

    private final TeamProjectRepositoryService service;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;

    public TeamProjectRepositoryController(TeamProjectRepositoryService service,
                                           ProjectRepository projectRepository,
                                           UserRepository userRepository) {
        this.service = service;
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
    }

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

    private Map<String, Object> repositoryView(TeamProjectRepositoryService.Binding b) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("repoId", b.repoId());
        out.put("repositoryKey", b.repositoryKey());
        out.put("repositoryName", b.repositoryName());
        out.put("codehubUrl", b.codehubUrl());
        out.put("canonicalRoot", b.canonicalRoot());
        out.put("gitBranchDefault", b.gitBranchDefault());
        out.put("primary", b.primary());
        out.put("sourceGroupAppId", b.sourceGroupAppId());
        return out;
    }

    @GetMapping("/{id}/repositories")
    public ApiResponse<?> repositories(@PathVariable("id") String projectId) {
        return ApiResponse.success(Map.of("items", service.listRepositories(projectId).stream()
                .map(this::repositoryView).toList()));
    }

    @PostMapping("/{id}/repositories")
    public ApiResponse<?> addRepository(@PathVariable("id") String projectId,
                                        @RequestBody Map<String, Object> body,
                                        HttpServletRequest request) {
        if (!canManage(request, projectId)) {
            return ApiResponse.error(403, "仅管理员或项目负责人可管理代码仓库");
        }
        Map<String, Object> result = service.bind(projectId,
                str(body.get("repositoryName")), str(body.get("canonicalRoot")),
                str(body.get("codehubUrl")), str(body.get("gitBranchDefault")),
                Boolean.TRUE.equals(body.get("primary")));
        if (Boolean.FALSE.equals(result.get("success"))) {
            return ApiResponse.error(400, String.valueOf(result.get("error")));
        }
        return ApiResponse.success(result);
    }

    @PutMapping("/{id}/repositories/{repositoryKey}")
    public ApiResponse<?> updateRepository(@PathVariable("id") String projectId,
                                           @PathVariable("repositoryKey") String repositoryKey,
                                           @RequestBody Map<String, Object> body,
                                           HttpServletRequest request) {
        if (!canManage(request, projectId)) {
            return ApiResponse.error(403, "仅管理员或项目负责人可管理代码仓库");
        }
        if (Boolean.TRUE.equals(body.get("primary"))) {
            Map<String, Object> result = service.setPrimary(projectId, repositoryKey);
            return Boolean.FALSE.equals(result.get("success"))
                    ? ApiResponse.error(400, String.valueOf(result.get("error")))
                    : ApiResponse.success(result);
        }
        // 分支/地址修改：重新绑定同路径即更新（bind 对已存在 key 走 update）
        TeamProjectRepositoryService.Binding target = service.listRepositories(projectId).stream()
                .filter(b -> b.repositoryKey().equals(repositoryKey)).findFirst().orElse(null);
        if (target == null) {
            return ApiResponse.error(404, "没有这个仓库：" + repositoryKey);
        }
        Map<String, Object> result = service.bind(projectId,
                str(body.getOrDefault("repositoryName", target.repositoryName())),
                target.canonicalRoot(),
                str(body.getOrDefault("codehubUrl", target.codehubUrl())),
                str(body.getOrDefault("gitBranchDefault", target.gitBranchDefault())),
                target.primary());
        if (Boolean.FALSE.equals(result.get("success"))) {
            return ApiResponse.error(400, String.valueOf(result.get("error")));
        }
        return ApiResponse.success(result);
    }

    @DeleteMapping("/{id}/repositories/{repositoryKey}")
    public ApiResponse<?> removeRepository(@PathVariable("id") String projectId,
                                           @PathVariable("repositoryKey") String repositoryKey,
                                           @RequestParam(value = "allowNoPrimary", defaultValue = "false") boolean allowNoPrimary,
                                           HttpServletRequest request) {
        if (!canManage(request, projectId)) {
            return ApiResponse.error(403, "仅管理员或项目负责人可管理代码仓库");
        }
        Map<String, Object> result = service.unbind(projectId, repositoryKey, allowNoPrimary);
        if (Boolean.FALSE.equals(result.get("success"))) {
            return ApiResponse.error(409, String.valueOf(result.get("error")));
        }
        return ApiResponse.success(result);
    }

    @PostMapping("/{id}/repository-groups/{appId}/sync")
    public ApiResponse<?> syncGroup(@PathVariable("id") String projectId,
                                    @PathVariable("appId") String appId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) {
        if (!canManage(request, projectId)) {
            return ApiResponse.error(403, "仅管理员或项目负责人可管理代码仓库");
        }
        boolean removeMissing = body != null && Boolean.TRUE.equals(body.get("removeMissing"));
        try {
            return ApiResponse.success(service.syncFromGroup(projectId, appId, removeMissing));
        } catch (IllegalArgumentException e) {
            return ApiResponse.error(404, e.getMessage());
        }
    }

    @GetMapping("/{id}/repository-groups")
    public ApiResponse<?> repositoryGroups(@PathVariable("id") String projectId) {
        return ApiResponse.success(Map.of("items", service.listRepositories(projectId).stream()
                .map(TeamProjectRepositoryService.Binding::sourceGroupAppId)
                .filter(g -> g != null && !g.isBlank())
                .distinct()
                .map(g -> Map.of("appId", g))
                .toList()));
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
