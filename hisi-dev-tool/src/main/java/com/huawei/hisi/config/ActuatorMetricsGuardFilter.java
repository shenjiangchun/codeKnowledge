package com.huawei.hisi.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.UserRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 2026-12-30 REL-5：Actuator 的端点由 {@code WebMvcEndpointHandlerMapping} 处理，<b>不经过</b>
 * {@code WebMvcConfigurer} 注册的拦截器（AdminOnlyInterceptor 管不到 /actuator/metrics、/actuator/prometheus——
 * 真机验证匿名可读）。这里用 Servlet Filter 兜住可观测面：
 * <ul>
 *   <li>{@code /actuator/health}（及子路径）保持匿名——看门狗与外部探针依赖；</li>
 *   <li>其余 {@code /actuator/**} 必须携带 ADMIN 角色的 Bearer 令牌：匿名 401、普通成员 403。</li>
 * </ul>
 * 路径用 {@link RoutePaths#of(HttpServletRequest)} 规范化，防 {@code ;params} / 百分号编码绕过。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class ActuatorMetricsGuardFilter implements Filter {

    private final JwtTokenProvider tokenProvider;
    private final ObjectProvider<UserRepository> userRepoProvider;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ActuatorMetricsGuardFilter(JwtTokenProvider tokenProvider,
                                      ObjectProvider<UserRepository> userRepoProvider) {
        this.tokenProvider = tokenProvider;
        this.userRepoProvider = userRepoProvider;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest http) || !(response instanceof HttpServletResponse resp)) {
            chain.doFilter(request, response);
            return;
        }
        String uri = RoutePaths.of(http);
        if (!uri.equals("/actuator") && !uri.startsWith("/actuator/")) {
            chain.doFilter(request, response);
            return;
        }
        boolean healthProbe = uri.equals("/actuator/health") || uri.startsWith("/actuator/health/");
        if (healthProbe) {
            chain.doFilter(request, response);
            return;
        }
        String role = adminRole(http);
        if (role == null) {
            writeError(resp, 401, "请先登录后再执行此操作");
            return;
        }
        if (!"ADMIN".equals(role)) {
            writeError(resp, 403, "仅管理员可执行此操作");
            return;
        }
        chain.doFilter(request, response);
    }

    /** 校验 Bearer 令牌并返回角色；无令牌/无效/账号已禁用返回 null。 */
    private String adminRole(HttpServletRequest http) {
        String authHeader = http.getHeader("Authorization");
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        String token = authHeader.substring("Bearer ".length());
        if (token.isBlank()) {
            return null;
        }
        try {
            Claims claims = tokenProvider.validateToken(token);
            String username = claims.getSubject();
            if (username == null) {
                return null;
            }
            UserRepository repo = userRepoProvider == null ? null : userRepoProvider.getIfAvailable();
            if (repo != null && repo.findStatusByUsername(username).map("DISABLED"::equals).orElse(false)) {
                return null;
            }
            return claims.get("role", String.class);
        } catch (JwtException | IllegalArgumentException e) {
            return null;
        }
    }

    private void writeError(HttpServletResponse resp, int code, String message) throws IOException {
        resp.setStatus(code);
        resp.setCharacterEncoding("UTF-8");
        resp.setContentType("application/json;charset=UTF-8");
        resp.getWriter().write(objectMapper.writeValueAsString(new ApiResponse<>(code, message, null)));
    }
}
