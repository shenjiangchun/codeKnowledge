package com.huawei.hisi.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * OTLP trace 上报端点（{@code /v1/traces}）的门卫：只允许本机回环访问。
 *
 * <p>被测目标进程由本工具拉起，其 OTel agent 把 span 上报到 {@code localhost:8080/v1/traces}——
 * 那是另一个 JVM，带不了用户 JWT，所以这个端点不能走 {@link AdminOnlyInterceptor}；
 * 但也不能因此变成匿名写入入口：只接受回环地址，其他机器一律 403。
 * 与 {@link McpEndpointFilter} 同口径；判「是不是这个端点」同样按路由解析后的路径（{@link RoutePaths#of}）——
 * {@code /v1/traces;x=1}、{@code /v1/trace%73} 这类照样路由到端点的写法也必须过闸。</p>
 */
@Component
public class OtlpLoopbackFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!"/v1/traces".equals(RoutePaths.of(request))) {
            chain.doFilter(request, response);
            return;
        }
        if (!isLoopback(request.getRemoteAddr())) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("OTLP trace endpoint is loopback-only");
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isLoopback(String remoteAddr) {
        return "127.0.0.1".equals(remoteAddr)
                || "0:0:0:0:0:0:0:1".equals(remoteAddr)
                || "::1".equals(remoteAddr);
    }
}
