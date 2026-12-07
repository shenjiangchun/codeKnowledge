package com.huawei.hisi.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * OTLP 上报端点的回环闸：非回环一律 403，路由照样能到达端点的变体写法（{@code /v1/traces;x=1}、{@code /v1/trace%73}）也不例外
 * （真机实测：原样比对 getRequestURI() 时，非回环来源经这两种写法得到 200，span 真的入了库）。
 */
class OtlpLoopbackFilterTest {

    private final OtlpLoopbackFilter filter = new OtlpLoopbackFilter();
    private MockHttpServletResponse response;
    private MockFilterChain chain;

    private void run(String method, String uri, String remote) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setRemoteAddr(remote);
        response = new MockHttpServletResponse();
        chain = new MockFilterChain();
        filter.doFilterInternal(request, response, chain);
    }

    @Test
    void loopbackReachesTheEndpointOnEverySpelling() throws Exception {
        for (String uri : List.of("/v1/traces", "/v1/traces;x=1", "/v1/trace%73", "/v1/traces/", "//v1/traces")) {
            run("POST", uri, "127.0.0.1");
            assertNotNull(chain.getRequest(), uri + " 回环照常放行");
            assertEquals(200, response.getStatus(), uri);
        }
        run("POST", "/v1/traces", "0:0:0:0:0:0:0:1");
        assertNotNull(chain.getRequest(), "IPv6 回环同样放行");
    }

    @Test
    void otherHostsAreRejectedOnEverySpelling() throws Exception {
        for (String uri : List.of("/v1/traces", "/v1/traces;x=1", "/v1/trace%73", "/v1/traces/", "//v1/traces", "/v1/./traces")) {
            run("POST", uri, "7.247.46.188");
            assertEquals(403, response.getStatus(), uri);
            assertEquals("OTLP trace endpoint is loopback-only", response.getContentAsString(), uri);
            assertNull(chain.getRequest(), uri + " 不能进控制器");
        }
    }

    @Test
    void otherPathsAreNotTouched() throws Exception {
        run("POST", "/v1/traces-other", "7.247.46.188");
        assertNotNull(chain.getRequest());
        assertEquals(200, response.getStatus());
        run("GET", "/api/apm/sessions", "7.247.46.188");
        assertNotNull(chain.getRequest());
        assertEquals(200, response.getStatus());
    }
}
