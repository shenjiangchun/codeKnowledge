package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.WorkspaceRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 多工作区（v7.0 M5.8）：列表登录可见；建/改/删/绑定项目仅管理员。
 * 跨工作区隔离沿用项目可见性与成员门（非成员访问私有项目 404/403），图谱匿名纯读不受影响。
 */
@RestController
@RequestMapping("/api/team/workspaces")
@RequiredArgsConstructor
public class WorkspaceController {

    private final WorkspaceRepository workspaceRepository;

    @GetMapping
    public ApiResponse<List<WorkspaceRepository.Workspace>> list() {
        return ApiResponse.success(workspaceRepository.findAll());
    }

    @PostMapping
    public ApiResponse<WorkspaceRepository.Workspace> create(HttpServletRequest request,
                                                             @RequestBody Map<String, Object> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<WorkspaceRepository.Workspace>builder().code(403).message("仅管理员可管理工作区").build();
        }
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<WorkspaceRepository.Workspace>builder().code(400).message("工作区名不能为空").build();
        }
        try {
            return ApiResponse.success(workspaceRepository.create(name.trim()));
        } catch (Exception e) {
            return ApiResponse.<WorkspaceRepository.Workspace>builder().code(409).message("工作区名已存在").build();
        }
    }

    @PutMapping("/{id}")
    public ApiResponse<Void> rename(HttpServletRequest request, @PathVariable Long id,
                                    @RequestBody Map<String, Object> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Void>builder().code(403).message("仅管理员可管理工作区").build();
        }
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        boolean ok = name != null && !name.isBlank() && workspaceRepository.rename(id, name.trim());
        return ok ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("工作区不存在").build();
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable Long id) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Void>builder().code(403).message("仅管理员可管理工作区").build();
        }
        return workspaceRepository.delete(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("工作区不存在").build();
    }

    /** 项目绑定到工作区（管理员）。 */
    @PutMapping("/{id}/projects/{projectId}")
    public ApiResponse<Void> bindProject(HttpServletRequest request, @PathVariable Long id,
                                         @PathVariable String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Void>builder().code(403).message("仅管理员可绑定项目").build();
        }
        if (workspaceRepository.findById(id).isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("工作区不存在").build();
        }
        workspaceRepository.bindProject(id, projectId);
        return ApiResponse.success(null);
    }

    /** 工作区下项目 id 列表（登录可见）。 */
    @GetMapping("/{id}/projects")
    public ApiResponse<List<String>> projects(@PathVariable Long id) {
        if (workspaceRepository.findById(id).isEmpty()) {
            return ApiResponse.<List<String>>builder().code(404).message("工作区不存在").build();
        }
        return ApiResponse.success(workspaceRepository.projectIds(id));
    }
}
