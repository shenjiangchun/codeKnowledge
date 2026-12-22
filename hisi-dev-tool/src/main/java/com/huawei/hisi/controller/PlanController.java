package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.PlanStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 计划审批（2026-12-22，Piora 内核借鉴 E1/E2）：模型提交的可审计划在这里批。
 * 只有管理员能看、能批（拦截器放行登录，角色在这里裁决）。
 */
@RestController
@RequestMapping("/api/team/plans")
public class PlanController {

    private final PlanStore planStore;

    public PlanController(PlanStore planStore) {
        this.planStore = planStore;
    }

    @GetMapping
    public ApiResponse<?> pending(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可查看计划审批");
        }
        return ApiResponse.success(Map.of("items", planStore.pending(100)));
    }

    @PostMapping("/{id}/approve")
    public ApiResponse<?> approve(@PathVariable("id") long id, HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可审批");
        }
        boolean ok = planStore.decide(id, true, null);
        return ok ? ApiResponse.success(Map.of("id", id, "status", "approved"))
                : ApiResponse.error(404, "计划不存在或已处理");
    }

    @PostMapping("/{id}/deny")
    public ApiResponse<?> deny(@PathVariable("id") long id, @RequestBody Map<String, String> body,
                               HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可审批");
        }
        boolean ok = planStore.decide(id, false, body == null ? "" : body.getOrDefault("reason", ""));
        return ok ? ApiResponse.success(Map.of("id", id, "status", "rejected"))
                : ApiResponse.error(404, "计划不存在或已处理");
    }
}
