package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.ToolAuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 修复运行的文件改动账（2026-12-22，Piora 内核借鉴 P2）：护栏在智能体 write/edit 前后捕获内容，
 * 跑完导入 agent_file_change；这里按 runId 取开发阶段（会话前缀 wb-dev-<runId>-）的改动汇总，交付审查用。
 * 管理员可读（拦截器放行登录，角色在这里裁决——内容里有代码）。
 */
@RestController
@RequestMapping("/api/workbench/runs")
public class FileChangesController {

    private final ToolAuditService toolAuditService;

    public FileChangesController(ToolAuditService toolAuditService) {
        this.toolAuditService = toolAuditService;
    }

    @GetMapping("/{runId}/file-changes")
    public ApiResponse<?> fileChanges(@PathVariable("runId") long runId, HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.error(403, "仅管理员可查看文件改动账");
        }
        return ApiResponse.success(Map.of("items", toolAuditService.fileChangesForRun(runId, 200)));
    }
}
