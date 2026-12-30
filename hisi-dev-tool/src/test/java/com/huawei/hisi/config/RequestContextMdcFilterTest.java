package com.huawei.hisi.config;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** REL-5（2026-12-30）：请求级 MDC reqId 写入/清理与响应头回写。 */
@DisplayName("RequestContextMdcFilter")
class RequestContextMdcFilterTest {

    @Test
    @DisplayName("请求期间 MDC 有 reqId、响应头 X-Request-Id 回写，结束后 MDC 清理")
    void setsMdcAndHeaderThenClears() throws Exception {
        RequestContextMdcFilter filter = new RequestContextMdcFilter();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/knowledge-graph/status");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicReference<String> seen = new AtomicReference<>();
        AtomicReference<String> attr = new AtomicReference<>();
        FilterChain chain = (request, response) -> {
            seen.set(MDC.get(RequestContextMdcFilter.MDC_KEY));
            attr.set((String) ((MockHttpServletRequest) request).getAttribute(RequestContextMdcFilter.MDC_KEY));
        };

        filter.doFilter(req, resp, chain);

        assertThat(seen.get()).isNotBlank().hasSize(8);
        assertThat(attr.get()).isEqualTo(seen.get());
        assertThat(resp.getHeader(RequestContextMdcFilter.HEADER)).isEqualTo(seen.get());
        assertThat(MDC.get(RequestContextMdcFilter.MDC_KEY)).isNull();
    }
}
