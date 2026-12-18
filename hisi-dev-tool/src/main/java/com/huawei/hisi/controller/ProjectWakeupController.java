package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.WakeupRepository;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目级唤醒规则聚合（F9）：「定时自动化」页把这些 issue 级规则一起列出来——issue 序号与标题、
 * 规则类型、绑定的智能体名、是否触发过、状态。只读。
 */
@RestController
@RequestMapping("/api/team/projects/{projectId}/wakeups")
@RequiredArgsConstructor
public class ProjectWakeupController {

    private final WakeupRepository wakeupRepository;
    private final AgentRepository agentRepository;
    private final ProjectAccessService accessService;

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list(HttpServletRequest request,
                                                       @PathVariable String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                projectId);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(403).message("无权访问该项目").build();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (WakeupRepository.WakeupInProject row : wakeupRepository.listByProject(projectId)) {
            WakeupRepository.Wakeup w = row.wakeup();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", w.id());
            m.put("issueId", w.issueId());
            m.put("issueIdentifier", row.issueIdentifier());
            m.put("issueTitle", row.issueTitle());
            m.put("kind", w.kind());
            m.put("active", w.active());
            m.put("lastFiredAt", w.lastFiredAt());
            m.put("agentId", w.agentId());
            m.put("agentName", w.agentId() == null ? null
                    : agentRepository.findById(w.agentId()).map(AgentRepository.Agent::name).orElse(null));
            out.add(m);
        }
        return ApiResponse.success(out);
    }
}
