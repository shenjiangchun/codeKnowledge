package com.huawei.hisi.v8;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.TeamProjectRepositoryService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v8 身份目录接口：前端据此把物理路径 / 团队项目 → 稳定 repoId，并在多仓库项目里选择具体仓库。
 *
 * <p>可见性口径与 {@code GET /api/team/projects} 一致：管理员可见全部；普通用户可见成员项目 + TEAM 可见项目。
 */
@RestController
@RequestMapping("/api/v8")
public class V8IdentityController {

    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final TeamProjectRepositoryService teamRepositoryService;
    private final JdbcTemplate jdbcTemplate;

    public V8IdentityController(ProjectRepository projectRepository, UserRepository userRepository,
                                TeamProjectRepositoryService teamRepositoryService,
                                JdbcTemplate jdbcTemplate) {
        this.projectRepository = projectRepository;
        this.userRepository = userRepository;
        this.teamRepositoryService = teamRepositoryService;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 当前身份模式 + 当前用户可见的全部项目仓库（带 repoId / projectId / projectKey）。 */
    @GetMapping("/identity")
    public ApiResponse<Map<String, Object>> identity(HttpServletRequest request) {
        List<Map<String, Object>> repos = visibleRepositories(request);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", V8Identity.isIdMode() ? "id" : "path");
        out.put("repos", repos);
        out.put("warnings", V8Identity.dataQualityWarnings());
        return ApiResponse.success(out);
    }

    /** 仓库列表别名（形状 {items:[...]}，与团队仓库接口一致）。 */
    @GetMapping("/repos")
    public ApiResponse<Map<String, Object>> repos(HttpServletRequest request) {
        return ApiResponse.success(Map.of("items", visibleRepositories(request)));
    }

    private List<Map<String, Object>> visibleRepositories(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        List<Project> projects;
        if (ctx != null && ctx.isAdmin()) {
            projects = projectRepository.findAll();
        } else {
            Long userId = ctx == null ? null : userRepository.findByUsername(ctx.username())
                    .map(UserRepository.UserWithPassword::id).orElse(null);
            projects = userId == null ? List.of() : projectRepository.findAllVisibleTo(userId);
        }
        Map<String, String> projectKeys = new LinkedHashMap<>();
        try {
            for (Map<String, Object> row : jdbcTemplate.queryForList("SELECT id, project_key FROM sys_project")) {
                Object id = row.get("id");
                Object key = row.get("project_key");
                if (id != null) {
                    projectKeys.put(String.valueOf(id), key == null ? null : String.valueOf(key));
                }
            }
        } catch (Exception ignored) {
            // 旧库尚未加 project_key 列
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Project p : projects) {
            String projectKey = projectKeys.get(p.id());
            if (projectKey == null || projectKey.isBlank()) {
                projectKey = V8Identity.slugify(p.name() == null || p.name().isBlank() ? p.id() : p.name());
            }
            for (TeamProjectRepositoryService.Binding b : teamRepositoryService.listRepositories(p.id())) {
                String root = b.canonicalRoot();
                String repoId = b.repoId();
                if (repoId == null || repoId.isBlank()) {
                    repoId = V8Identity.deterministicRepoIdForPath(root == null ? "" : root);
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("repoId", repoId);
                row.put("projectId", p.id());
                row.put("projectKey", projectKey);
                row.put("projectName", p.name());
                row.put("repositoryKey", b.repositoryKey());
                row.put("repositoryName", b.repositoryName());
                row.put("canonicalRoot", root);
                row.put("gitBranchDefault", b.gitBranchDefault());
                row.put("primary", b.primary());
                row.put("sourceGroupAppId", b.sourceGroupAppId());
                out.add(row);
            }
        }
        return out;
    }
}
