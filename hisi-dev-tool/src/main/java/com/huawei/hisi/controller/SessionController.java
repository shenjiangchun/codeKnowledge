package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.SessionRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 统一会话页（v7.0 M4.2）：平台会话 + 运行时 CLI 会话，仅本人可见/可读。
 */
@RestController
@RequestMapping("/api/team/sessions")
@RequiredArgsConstructor
public class SessionController {

    private final SessionRepository sessionRepository;

    @GetMapping
    public ApiResponse<List<SessionRepository.Session>> list(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<List<SessionRepository.Session>>builder().code(401).message("请先登录").build();
        }
        return ApiResponse.success(sessionRepository.listByOwner(ctx.username()));
    }

    /** 会话转录（CLI 会话 = 任务转录；平台会话暂无转录，如实返回空）。他人会话 403。 */
    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(HttpServletRequest request, @PathVariable Long id) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || ctx.username() == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        SessionRepository.Session session = sessionRepository.findById(id).orElse(null);
        if (session == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("会话不存在").build();
        }
        if (!session.owner().equals(ctx.username()) && !ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("他人会话不可读").build();
        }
        return ApiResponse.success(Map.of("session", session));
    }
}
