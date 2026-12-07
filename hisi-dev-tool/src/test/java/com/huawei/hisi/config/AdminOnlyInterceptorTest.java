package com.huawei.hisi.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AdminOnlyInterceptor 单测：/api/workflow/** 全部端点（含 GET 流式/报告读取）要求登录，
 * 未携带有效 token 返回 401；非 workflow 路径保持原有放行/ADMIN 语义不变（零回归）。
 */
class AdminOnlyInterceptorTest {

    private AdminOnlyInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = new AdminOnlyInterceptor();
    }

    /** 用 Spring 自带的请求替身：拦截器按框架解析路由路径，需要替身提供 servlet 映射等信息（手写 mock 没有）。 */
    private HttpServletRequest request(String method, String uri, SecurityContext ctx) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        if (ctx != null) {
            req.setAttribute(SecurityContext.ATTR_NAME, ctx);
        }
        return req;
    }

    private HttpServletResponse response() throws Exception {
        HttpServletResponse resp = mock(HttpServletResponse.class);
        when(resp.getWriter()).thenReturn(new PrintWriter(new StringWriter()));
        return resp;
    }

    @Test
    @DisplayName("workflow GET 未登录：401 且拦截")
    void workflowGetUnauthenticatedReturns401() throws Exception {
        HttpServletRequest req = request("GET", "/api/workflow/sessions/s1/report", null);
        HttpServletResponse resp = response();

        boolean allowed = interceptor.preHandle(req, resp, new Object());

        assertThat(allowed).isFalse();
        verify(resp).setStatus(401);
    }

    @Test
    @DisplayName("workflow GET 已登录（非管理员）：放行（读操作只要求登录）")
    void workflowGetAuthenticatedNonAdminPasses() throws Exception {
        HttpServletRequest req = request("GET", "/api/workflow/sessions/s1/report",
                new SecurityContext("alice", "USER"));
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("workflow POST 已登录但非管理员：403")
    void workflowPostNonAdminReturns403() throws Exception {
        HttpServletRequest req = request("POST", "/api/workflow/start",
                new SecurityContext("alice", "USER"));
        HttpServletResponse resp = response();

        boolean allowed = interceptor.preHandle(req, resp, new Object());

        assertThat(allowed).isFalse();
        verify(resp).setStatus(403);
    }

    @Test
    @DisplayName("workflow POST 管理员：放行")
    void workflowPostAdminPasses() throws Exception {
        HttpServletRequest req = request("POST", "/api/workflow/start",
                new SecurityContext("root", "ADMIN"));
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("workflow OPTIONS 预检：放行（浏览器预检不携带 token）")
    void workflowOptionsPasses() throws Exception {
        HttpServletRequest req = request("OPTIONS", "/api/workflow/start", null);
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("非豁免 GET 未登录：401（v6.0 T1.4 读接口登录可见）")
    void nonWorkflowGetUnauthenticatedReturns401() throws Exception {
        HttpServletRequest req = request("GET", "/api/search/semantic", null);
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isFalse();
        verify(resp).setStatus(401);
    }

    @Test
    @DisplayName("健康检查 GET：匿名放行（前端重启探测）")
    void healthGetAnonymousPasses() throws Exception {
        HttpServletRequest req = request("GET", "/api/ram/health", null);
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("普通 GET 已登录（非管理员）：放行（读操作只要求登录）")
    void generalGetAuthenticatedNonAdminPasses() throws Exception {
        HttpServletRequest req = request("GET", "/api/search/semantic",
                new SecurityContext("alice", "USER"));
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("非 workflow 的 POST 未登录：仍 401（零回归）")
    void nonWorkflowPostUnauthenticatedStill401() throws Exception {
        HttpServletRequest req = request("POST", "/api/projects", null);
        HttpServletResponse resp = response();

        boolean allowed = interceptor.preHandle(req, resp, new Object());

        assertThat(allowed).isFalse();
        verify(resp).setStatus(401);
    }

    // ───────── 规则里的路径按路由解析口径匹配（v6.0：/api/%75sers 曾绕过「/api/users 的 GET 需要 ADMIN」） ─────────

    @Test
    @DisplayName("/api/users 的 GET 需要 ADMIN：带路径参数或百分号编码的写法同样 403")
    void usersGetRequiresAdminOnEverySpelling() throws Exception {
        for (String uri : List.of("/api/users", "/api/users;x=1", "/api/%75sers", "/api/use%72s", "/api/users/7")) {
            HttpServletResponse resp = response();

            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("alice", "MEMBER")), resp, new Object()))
                    .as(uri).isFalse();
            verify(resp).setStatus(403);
        }
        for (String uri : List.of("/api/users", "/api/users;x=1", "/api/%75sers")) {
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("root", "ADMIN")), response(), new Object()))
                    .as(uri).isTrue();
        }
    }

    @Test
    @DisplayName("健康检查的编码写法：匿名照常放行（路由解码后就是 /api/ram/health）；其它接口的编码写法照常要登录")
    void healthSpellingStaysAnonymousAndOthersStayLoginRequired() throws Exception {
        assertThat(interceptor.preHandle(request("GET", "/api/ram/healt%68", null), response(), new Object())).isTrue();

        for (String uri : List.of("/api/search/history", "/api/search/history;x=1", "/api/search/histor%79", "/api/workbench/items")) {
            HttpServletResponse resp = response();

            assertThat(interceptor.preHandle(request("GET", uri, null), resp, new Object())).as(uri).isFalse();
            verify(resp).setStatus(401);
        }
    }

    @Test
    @DisplayName("登录即可进入的两类写操作：带参数或编码的写法同样交给控制器裁决；其余项目写操作成员仍是 403")
    void controllerDecidedEndpointsAreRecognisedOnEverySpelling() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String uri : List.of("/api/team/projects/7/members", "/api/team/projects;x=1/7/members")) {
            assertThat(interceptor.preHandle(request("POST", uri, member), response(), new Object())).as(uri).isTrue();
        }
        assertThat(interceptor.preHandle(request("POST", "/api/team/bind", member), response(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request("POST", "/api/team/bin%64", member), response(), new Object())).isTrue();

        for (String uri : List.of("/api/team/projects", "/api/team/projects/7", "/api/team/projects/7/members/../roles",
                "/api/team/projects;x=1", "/api/team/bind/other")) {
            HttpServletResponse resp = response();

            assertThat(interceptor.preHandle(request("POST", uri, member), resp, new Object())).as(uri).isFalse();
            verify(resp).setStatus(403);
        }
    }

    // ───────── v2 工作流路由（/api/v2/workflow/**）与 v1 采用同一套规则 ─────────

    @Test
    @DisplayName("v2 workflow GET 未登录：401 且拦截")
    void v2WorkflowGetUnauthenticatedReturns401() throws Exception {
        HttpServletRequest req = request("GET", "/api/v2/workflow/sessions/s1/stream", null);
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isFalse();
        verify(resp).setStatus(401);
    }

    @Test
    @DisplayName("v2 workflow GET 已登录（非管理员）：放行")
    void v2WorkflowGetAuthenticatedNonAdminPasses() throws Exception {
        HttpServletRequest req = request("GET", "/api/v2/workflow/sessions/s1/report",
                new SecurityContext("alice", "USER"));
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isTrue();
    }

    @Test
    @DisplayName("v2 workflow POST 已登录但非管理员：403")
    void v2WorkflowPostNonAdminReturns403() throws Exception {
        HttpServletRequest req = request("POST", "/api/v2/workflow/start",
                new SecurityContext("alice", "USER"));
        HttpServletResponse resp = response();

        assertThat(interceptor.preHandle(req, resp, new Object())).isFalse();
        verify(resp).setStatus(403);
    }
}
