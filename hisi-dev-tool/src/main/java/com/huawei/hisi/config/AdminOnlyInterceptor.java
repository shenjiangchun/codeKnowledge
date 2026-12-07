package com.huawei.hisi.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Slf4j
@Component
public class AdminOnlyInterceptor implements HandlerInterceptor {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        String method = request.getMethod();
        // 规则里的路径按路由解析后的口径取（去路径参数、百分号解码）：原样比对时 /api/%75sers 照样路由到 /api/users，
        // 却不命中「/api/users 的 GET 需要 ADMIN」（v6.0 真机实测）
        String uri = RoutePaths.of(request);

        // OPTIONS 预检请求放行（浏览器预检不携带 token）
        if ("OPTIONS".equals(method)) {
            return true;
        }

        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);

        // /api/workflow/**、/api/v2/workflow/** 与 /api/workbench/** 的全部端点（含 GET 流式/报告读取）要求登录：
        // 未携带有效 token 返回 401
        if ((uri.startsWith("/api/workflow/") || uri.startsWith("/api/v2/workflow/")
                || uri.startsWith("/api/workbench/")) && ctx == null) {
            writeError(response, HttpStatus.UNAUTHORIZED, 401, "请先登录后再执行此操作");
            return false;
        }

        // GET 请求：登录可见（v6.0 T1.4）。匿名放行仅限健康检查；
        // /api/users/** 的 GET 仍要求 ADMIN（历史口径，落到下方统一检查）。
        if ("GET".equals(method)) {
            if (uri.startsWith("/api/users")) {
                // fall through 到 ADMIN 检查
            } else if (ctx == null && !uri.equals("/api/ram/health")) {
                writeError(response, HttpStatus.UNAUTHORIZED, 401, "请先登录后再执行此操作");
                return false;
            } else {
                return true;
            }
        }

        // POST/PUT/DELETE 及 /api/users/** 的 GET — 检查 ADMIN 权限
        if (ctx == null) {
            writeError(response, HttpStatus.UNAUTHORIZED, 401, "请先登录后再执行此操作");
            return false;
        }

        // v6.0 team-platform：项目成员管理写操作（/api/team/projects/{id}/members）登录即可进入，
        // 由 ProjectRegistryController 按 ADMIN / 该项目 LEAD 双角色裁决
        if (uri.startsWith("/api/team/projects/") && uri.contains("/members")) {
            return true;
        }

        // v6.0 team-platform：multica 账号绑定（POST /api/team/bind）登录即可进入，
        // 由 TeamBindingController 裁决（首次绑定自服务；换绑/解绑需 ADMIN）
        if (uri.equals("/api/team/bind") && "POST".equals(method)) {
            return true;
        }

        if (!ctx.isAdmin()) {
            writeError(response, HttpStatus.FORBIDDEN, 403, "仅管理员可执行此操作");
            return false;
        }

        return true;
    }

    private void writeError(HttpServletResponse response, HttpStatus status, int code, String message)
            throws Exception {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(new ApiResponse<>(code, message, null)));
    }
}
