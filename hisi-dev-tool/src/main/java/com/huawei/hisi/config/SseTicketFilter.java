package com.huawei.hisi.config;

import com.huawei.hisi.service.SseTicketService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * SSE 一次性票据校验（v6.0 T1.4）。
 *
 * <p>只拦截 SSE 流路径（EventSource 无法携带 Authorization 头）：
 * {@code /api/workflow|v2/workflow|ram|merge-analysis/sessions/{sid}/stream}。
 * 校验 {@code ?ticket=}（60 秒、一次性、绑定路径），失败返回 401；
 * 成功则把票据身份写入 {@link SecurityContext} 供后续拦截器与控制器使用。</p>
 *
 * <p>是不是流路径、票据绑定的路径对不对，都按路由解析后的路径判断（{@link RoutePaths#of}）：
 * 否则 {@code /stream;x=1} 这类写法会绕过本过滤器，落到后面按登录闸处理。
 * 工作流前端只走 {@code /api/v2/workflow}——2026-12-08 全量 E2E 实测，白名单漏了 v2 前缀时
 * 「AI 深度分析」页面换到了票、带票打开流却是 401，面板永远停在「待执行」。</p>
 *
 * <p>票据服务经 {@link ObjectProvider} 惰性获取：@WebMvcTest 切片不扫描
 * {@code @Service}，切片环境下本过滤器直接放行（相关用例不覆盖票据语义）。</p>
 */
@Component
public class SseTicketFilter extends OncePerRequestFilter {

    private static final String[] SSE_STREAM_PATHS = {
            "/api/workflow/sessions/",
            "/api/v2/workflow/sessions/",
            "/api/ram/sessions/",
            "/api/merge-analysis/sessions/",
    };

    private final ObjectProvider<SseTicketService> sseTicketServiceProvider;

    public SseTicketFilter(ObjectProvider<SseTicketService> sseTicketServiceProvider) {
        this.sseTicketServiceProvider = sseTicketServiceProvider;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = RoutePaths.of(request);
        for (String prefix : SSE_STREAM_PATHS) {
            if (uri.startsWith(prefix) && uri.endsWith("/stream")) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SseTicketService sseTicketService = sseTicketServiceProvider.getIfAvailable();
        if (sseTicketService == null) {
            // 测试切片环境：无票据服务，放行
            chain.doFilter(request, response);
            return;
        }
        SecurityContext ctx = sseTicketService.consume(request.getParameter("ticket"), RoutePaths.of(request));
        if (ctx == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":401,\"message\":\"SSE 票据无效或已过期\"}");
            return;
        }
        request.setAttribute(SecurityContext.ATTR_NAME, ctx);
        chain.doFilter(request, response);
    }
}
