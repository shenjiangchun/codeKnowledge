package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.ToolAuditService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 工具审批（2026-12-22，Piora 内核借鉴 P1）：ask/review 门禁模式拦下的写/执行类工具调用在这里批。
 * 批准按「工具 + 参数指纹」生效——同一工具换一组参数就是另一张审批单，授权不会顺延。
 * 只有管理员能看、能批（拦截器放行登录，角色在这里裁决）。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/tool-approvals")
public class ToolApprovalController {

    private final ToolAuditService toolAuditService;

    public ToolApprovalController(ToolAuditService toolAuditService) {
        this.toolAuditService = toolAuditService;
    }

    @GetMapping
    public ApiResponse<?> pending(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可查看工具审批");
        }
        return ApiResponse.success(Map.of("items", toolAuditService.pendingApprovals(100)));
    }

    @PostMapping("/{id}/approve")
    public ApiResponse<?> approve(@PathVariable("id") long id, HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可审批");
        }
        boolean ok = toolAuditService.decide(id, true);
        return ok ? ApiResponse.success(Map.of("id", id, "status", "approved"))
                : ApiResponse.error(404, "审批单不存在或已处理");
    }

    @PostMapping("/{id}/deny")
    public ApiResponse<?> deny(@PathVariable("id") long id, HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可审批");
        }
        boolean ok = toolAuditService.decide(id, false);
        return ok ? ApiResponse.success(Map.of("id", id, "status", "denied"))
                : ApiResponse.error(404, "审批单不存在或已处理");
    }
}
