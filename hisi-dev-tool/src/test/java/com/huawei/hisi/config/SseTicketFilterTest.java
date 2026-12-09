package com.huawei.hisi.config;

import com.huawei.hisi.service.SseTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * SSE 一次性票据过滤器（v6.0 T1.4）。
 *
 * <p>2026-12-08 全量 E2E 真机实测：工作流前端早已只走 {@code /api/v2/workflow}（/api/workflow 前缀已退役），
 * 白名单漏了 v2 前缀——页面换到了票，带票打开流却落回登录闸 401，「AI 深度分析」面板永远停在「待执行」。
 * 同一次把「是不是流路径」从原样 URI 改成路由解析后的路径，与其它几处门卫同一口径。</p>
 */
class SseTicketFilterTest {

    private static final String V2_STREAM = "/api/v2/workflow/sessions/s1/stream";

    private final SseTicketService service = new SseTicketService();
    private final SseTicketFilter filter = new SseTicketFilter(providerOf(service));
    private MockHttpServletResponse response;
    private MockFilterChain chain;

    /** ObjectProvider 不是函数接口（有两个抽象方法），测试里手写一个固定返回同一个 bean 的实现。 */
    private static ObjectProvider<SseTicketService> providerOf(SseTicketService service) {
        return new ObjectProvider<>() {
            @Override
            public SseTicketService getObject() {
                return service;
            }

            @Override
            public SseTicketService getObject(Object... args) {
                return service;
            }

            @Override
            public SseTicketService getIfAvailable() {
                return service;
            }
        };
    }

    private void run(String uri, String ticket) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        if (ticket != null) {
            request.setParameter("ticket", ticket);
        }
        response = new MockHttpServletResponse();
        chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
    }

    @Test
    void v2WorkflowStreamNeedsATicket() throws Exception {
        run(V2_STREAM, null);
        assertEquals(401, response.getStatus(), "无票据 401");
        assertNull(chain.getRequest(), "不进控制器");

        String ticket = service.mint("alice", "MEMBER", V2_STREAM);
        run(V2_STREAM, ticket);
        assertEquals(200, response.getStatus(), "带票放行");
        assertNotNull(chain.getRequest());
        MockHttpServletRequest passed = (MockHttpServletRequest) chain.getRequest();
        SecurityContext ctx = (SecurityContext) passed.getAttribute(SecurityContext.ATTR_NAME);
        assertNotNull(ctx, "票据身份写进请求，供后续拦截器与控制器使用");
        assertEquals("alice", ctx.username());
        assertEquals("MEMBER", ctx.role());

        run(V2_STREAM, ticket);
        assertEquals(401, response.getStatus(), "票据只能用一次");
    }

    @Test
    void ticketBoundToTheCanonicalPathOpensEverySpellingOfTheSameRoute() throws Exception {
        // 票据一次性：每种写法各换一张，都绑定规范路径
        for (String uri : List.of(V2_STREAM, V2_STREAM + ";x=1", V2_STREAM + "/", "/api/v2/workflow/sessions/s1/str%65am")) {
            run(uri, service.mint("alice", "MEMBER", V2_STREAM));
            assertEquals(200, response.getStatus(), uri + " 路由认得出的写法都要走票据校验，且认同一张票");
            assertNotNull(chain.getRequest(), uri);
        }
    }

    @Test
    void ticketForAnotherStreamIsRejected() throws Exception {
        String ticket = service.mint("alice", "MEMBER", "/api/ram/sessions/s1/stream");
        run(V2_STREAM, ticket);
        assertEquals(401, response.getStatus(), "绑定别的路径的票据不能用在工作流流上");
        assertNull(chain.getRequest());

        run(V2_STREAM, "no-such-ticket");
        assertEquals(401, response.getStatus(), "不存在的票据 401");
    }

    @Test
    void everyWhitelistedStreamFamilyIsGated() throws Exception {
        for (String uri : List.of(
                V2_STREAM,
                "/api/ram/sessions/s1/stream", "/api/merge-analysis/sessions/s1/stream")) {
            run(uri, null);
            assertEquals(401, response.getStatus(), uri + " 无票据应 401");
            run(uri, service.mint("alice", "MEMBER", uri));
            assertEquals(200, response.getStatus(), uri + " 带票放行");
        }
    }

    @Test
    void retiredV1PrefixIsNoLongerATicketPath() throws Exception {
        // /api/workflow 前缀已退役（v1 基类不再注册为控制器，该路径没有处理器）：
        // 既换不到票，本过滤器也不拦，交给后续链路按「无此接口」处理
        String v1 = "/api/workflow/sessions/s1/stream";
        assertFalse(service.isAllowedPath(v1));

        run(v1, null);
        assertEquals(200, response.getStatus(), "本过滤器不再处理退役前缀");
        assertNotNull(chain.getRequest());
        MockHttpServletRequest passed = (MockHttpServletRequest) chain.getRequest();
        assertNull(passed.getAttribute(SecurityContext.ATTR_NAME), "没有票据就不写入身份");
    }

    @Test
    void otherPathsAreNotTouched() throws Exception {
        for (String uri : List.of(
                "/api/v2/workflow/sessions/s1/events", "/api/v2/workflow/sessions/s1/report",
                "/api/ram/sessions", "/api/ram/sessions/s1", "/api/users")) {
            run(uri, null);
            assertEquals(200, response.getStatus(), uri + " 不是流路径，本过滤器不管");
            assertNotNull(chain.getRequest(), uri);
            MockHttpServletRequest passed = (MockHttpServletRequest) chain.getRequest();
            assertNull(passed.getAttribute(SecurityContext.ATTR_NAME), uri + " 没有票据就不写入身份");
        }
    }

    @Test
    void withoutTheTicketServiceEverythingPasses() throws Exception {
        // @WebMvcTest 切片：没有票据服务 bean
        SseTicketFilter bare = new SseTicketFilter(providerOf(null));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", V2_STREAM);
        MockHttpServletResponse bareResponse = new MockHttpServletResponse();
        MockFilterChain bareChain = new MockFilterChain();
        bare.doFilter(request, bareResponse, bareChain);
        assertNotNull(bareChain.getRequest());
        assertEquals(200, bareResponse.getStatus());
    }
}
