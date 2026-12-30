package com.huawei.hisi.config;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.UUID;

/**
 * 2026-12-30 REL-5：给每个 HTTP 请求生成 8 位 requestId，写入 MDC（日志 pattern 输出 {@code [%X{reqId}]}）
 * 并回写响应头 {@code X-Request-Id}，便于把一次请求的多条日志串起来排查；
 * 此前全仓没有 MDC，日志里没有任何请求关联标识。
 *
 * <p>高优先级 Filter：确保早于业务 Filter/拦截器执行、晚于链结束后清理 MDC，避免线程复用串号。</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestContextMdcFilter implements Filter {

    public static final String MDC_KEY = "reqId";
    public static final String HEADER = "X-Request-Id";

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String reqId = null;
        try {
            if (request instanceof HttpServletRequest http) {
                reqId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
                MDC.put(MDC_KEY, reqId);
                http.setAttribute(MDC_KEY, reqId);
                if (response instanceof HttpServletResponse httpResp) {
                    httpResp.setHeader(HEADER, reqId);
                }
            }
            chain.doFilter(request, response);
        } finally {
            if (reqId != null) {
                MDC.remove(MDC_KEY);
            }
        }
    }
}
