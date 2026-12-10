package com.huawei.hisi.config;

import com.huawei.hisi.repository.UserRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Slf4j
@Component
public class JwtAuthFilter implements Filter {

    private static final String AUTH_HEADER = "Authorization";
    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtTokenProvider tokenProvider;
    private final ObjectProvider<UserRepository> userRepoProvider;

    public JwtAuthFilter(JwtTokenProvider tokenProvider, ObjectProvider<UserRepository> userRepoProvider) {
        this.tokenProvider = tokenProvider;
        this.userRepoProvider = userRepoProvider;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;

        String authHeader = httpRequest.getHeader(AUTH_HEADER);
        String token = null;
        if (authHeader != null && authHeader.startsWith(BEARER_PREFIX)) {
            token = authHeader.substring(BEARER_PREFIX.length());
        } else {
            // SSE/EventSource 无法携带 Authorization 头，回退到 ?token= 查询参数
            // （镜像 WebSocket 的 JwtHandshakeInterceptor 握手鉴权方式）。
            token = httpRequest.getParameter("token");
        }
        if (token != null && !token.isBlank()) {
            try {
                Claims claims = tokenProvider.validateToken(token);
                String username = claims.getSubject();
                String role = claims.get("role", String.class);
                // v7.0 M1：禁用的账号即使持有未过期令牌也一律失效（每请求一次索引查询）。
                // 仓储以 ObjectProvider 弱依赖：WebMvcTest 切片无该 bean 时跳过检查（切片内不加载本过滤器语义）。
                UserRepository repo = userRepoProvider.getIfAvailable();
                if (repo != null
                        && repo.findStatusByUsername(username).map("DISABLED"::equals).orElse(false)) {
                    log.debug("Token of disabled user ignored: {}", username);
                } else {
                    httpRequest.setAttribute(SecurityContext.ATTR_NAME,
                            new SecurityContext(username, role));
                }
            } catch (JwtException e) {
                log.debug("Invalid JWT token: {}", e.getMessage());
            }
        }

        chain.doFilter(request, response);
    }
}
