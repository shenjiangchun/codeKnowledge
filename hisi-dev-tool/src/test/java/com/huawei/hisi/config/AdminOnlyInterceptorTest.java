package com.huawei.hisi.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.mockito.InOrder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AdminOnlyInterceptor 单测（2026-12-08 拍板：按读写语义区分，纯读类业务接口匿名免登录）：
 * <ul>
 *   <li>纯读业务 GET 与 13 个严格纯读 POST：匿名 200 放行；</li>
 *   <li>依赖登录身份的团队读（/api/team/**）与系统配置读（/api/settings/**）：匿名 401，登录成员 200；</li>
 *   <li>敏感管理读（/api/users/**）、带写副作用 GET（保存快照 persist!=false、/api/git/commits）与写操作：
 *       匿名 401，普通成员 403，管理员 200（所有规则均按 RoutePaths 规范化路径匹配，防 ;params / %xx 绕过）。</li>
 * </ul>
 */
class AdminOnlyInterceptorTest {

    private AdminOnlyInterceptor interceptor;

    @BeforeEach
    void setUp() {
        interceptor = new AdminOnlyInterceptor();
    }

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
    @DisplayName("OPTIONS 预检：匿名放行")
    void optionsPassesAnonymously() throws Exception {
        assertThat(interceptor.preHandle(request("OPTIONS", "/api/workflow/start", null), response(), new Object())).isTrue();
    }

    @Test
    @DisplayName("纯读业务 GET（含 workflow/workbench/search/ram/kg/health 及编码写法）：匿名免登录放行")
    void pureReadBusinessGetsPassAnonymously() throws Exception {
        for (String uri : List.of(
                "/api/ram/health",
                "/api/ram/healt%68",
                "/api/projects/list",
                "/api/v2/knowledge-graph/projects",
                "/api/search/semantic",
                "/api/search/history",
                "/api/search/histor%79",
                "/api/search/history;x=1",
                "/api/workbench/items",
                "/api/workflow/sessions/s1/report",
                "/api/v2/workflow/sessions/s1/report",
                "/api/v2/workflow/definitions",
                "/api/ram/sessions"
        )) {
            assertThat(interceptor.preHandle(request("GET", uri, null), response(), new Object()))
                    .as("anon GET " + uri).isTrue();
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("alice", "MEMBER")), response(), new Object()))
                    .as("member GET " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("13 个严格纯读 POST 接口（含编码与矩阵参数写法）：匿名免登录放行")
    void readOnlyPostEndpointsPassAnonymously() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        List<String> readOnlyPosts = List.of(
                "/api/log/query",
                "/api/vector-search/v2",
                "/api/search/semantic/v2",
                "/api/merge-analysis/diff",
                "/api/prompts/extract-variables",
                "/api/prompts/my_key/render",
                "/api/chat/_list",
                "/api/impact/analyze",
                "/api/impact/testcases",
                "/api/impact/risk",
                "/api/impact/batch",
                "/api/ops/analysis/impact",
                "/api/ops/logs/download",
                "/api/log/quer%79",
                "/api/vector-search;x=1/v2"
        );
        for (String uri : readOnlyPosts) {
            assertThat(interceptor.preHandle(request("POST", uri, null), response(), new Object()))
                    .as("anon POST " + uri).isTrue();
            assertThat(interceptor.preHandle(request("POST", uri, member), response(), new Object()))
                    .as("member POST " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("依赖身份/配置的只读 GET（/api/team/**，含编码写法）：匿名 401，已登录成员 200")
    void loginRequiredReadGetsBlockAnonymousAndAllowMember() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String uri : List.of(
                "/api/team/projects",
                "/api/team/projects;x=1",
                "/api/team/project%73",
                "/api/team/projects/p1/paths/resolve"
        )) {
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("GET", uri, null), unauth, new Object()))
                    .as("anon GET " + uri).isFalse();
            verify(unauth).setStatus(401);

            assertThat(interceptor.preHandle(request("GET", uri, member), response(), new Object()))
                    .as("member GET " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("服务配置读（/api/settings/config、/api/settings/proxy，含编码写法）需要 ADMIN：匿名 401，成员 403，管理员 200")
    void settingsConfigReadRequiresAdminOnEverySpelling() throws Exception {
        for (String uri : List.of(
                "/api/settings/config",
                "/api/settings/proxy",
                "/api/settings;x=1/config",
                "/api/setting%73/config"
        )) {
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("GET", uri, null), unauth, new Object()))
                    .as("anon GET " + uri).isFalse();
            verify(unauth).setStatus(401);

            HttpServletResponse forbidden = response();
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("alice", "MEMBER")), forbidden, new Object()))
                    .as("member GET " + uri).isFalse();
            verify(forbidden).setStatus(403);

            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("root", "ADMIN")), response(), new Object()))
                    .as("admin GET " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("写操作、外部探活与算力生成 POST（含畸形多段路径）：匿名 401，成员 403，管理员放行")
    void writeAndLlmPostEndpointsRequireAdmin() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        SecurityContext admin = new SecurityContext("root", "ADMIN");
        for (String uri : List.of(
                "/api/projects",
                "/api/workflow/start",
                "/api/v2/workflow/start",
                "/api/v2/log/analyze",
                "/api/knowledge-graph/test-suggestions",
                "/api/v2/knowledge-graph/refactor-suggestions",
                "/api/chat/ram",
                "/api/prompts/a/b/render",
                "/api/prompts//render",
                "/api/workbench/intranet/test-connection/codehub"
        )) {
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("POST", uri, null), unauth, new Object()))
                    .as("anon POST " + uri).isFalse();
            verify(unauth).setStatus(401);

            HttpServletResponse forbidden = response();
            assertThat(interceptor.preHandle(request("POST", uri, member), forbidden, new Object()))
                    .as("member POST " + uri).isFalse();
            verify(forbidden).setStatus(403);

            assertThat(interceptor.preHandle(request("POST", uri, admin), response(), new Object()))
                    .as("admin POST " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("/api/users 的 GET 需要 ADMIN：匿名 401，成员任何写法 403，管理员 200")
    void usersGetRequiresAdminOnEverySpelling() throws Exception {
        for (String uri : List.of("/api/users", "/api/users;x=1", "/api/%75sers", "/api/use%72s", "/api/users/7")) {
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("GET", uri, null), unauth, new Object()))
                    .as("anon " + uri).isFalse();
            verify(unauth).setStatus(401);

            HttpServletResponse forbidden = response();
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("alice", "MEMBER")), forbidden, new Object()))
                    .as("member " + uri).isFalse();
            verify(forbidden).setStatus(403);
        }
        for (String uri : List.of("/api/users", "/api/users;x=1", "/api/%75sers")) {
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("root", "ADMIN")), response(), new Object()))
                    .as("admin " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("带写副作用的 GET：保存快照（persist!=false）匿名 401、登录成员与管理员放行（拍板 2026-12-19）；/api/git/commits 仍仅管理员；persist=false 匿名放行")
    void snapshotPersistRequiresLoginAndGitCommitsRequireAdmin() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        SecurityContext admin = new SecurityContext("root", "ADMIN");

        for (String persist : new String[]{null, "true", "TRUE"}) {
            // 匿名不能触发落快照：拍板是「登录即可」，放行成员时这条曾掉进匿名纯读（真机匿名 persist=true 返回 200）
            MockHttpServletRequest anonReq = new MockHttpServletRequest("GET", "/api/architecture-diagnosis/report");
            if (persist != null) anonReq.setParameter("persist", persist);
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(anonReq, unauth, new Object())).as("anon persist=" + persist).isFalse();
            verify(unauth).setStatus(401);

            MockHttpServletRequest memberReq = new MockHttpServletRequest("GET", "/api/architecture-diagnosis/report");
            if (persist != null) memberReq.setParameter("persist", persist);
            memberReq.setAttribute(SecurityContext.ATTR_NAME, member);
            assertThat(interceptor.preHandle(memberReq, response(), new Object())).as("member persist=" + persist).isTrue();

            MockHttpServletRequest adminReq = new MockHttpServletRequest("GET", "/api/architecture-diagnosis/report");
            if (persist != null) adminReq.setParameter("persist", persist);
            adminReq.setAttribute(SecurityContext.ATTR_NAME, admin);
            assertThat(interceptor.preHandle(adminReq, response(), new Object())).as("admin persist=" + persist).isTrue();
        }

        // 显式 persist=false 是纯实时只读，匿名免登录即可访问
        MockHttpServletRequest anonReadReport = new MockHttpServletRequest("GET", "/api/architecture-diagnosis/report");
        anonReadReport.setParameter("persist", "false");
        assertThat(interceptor.preHandle(anonReadReport, response(), new Object())).isTrue();

        for (String uri : List.of("/api/git/commits", "/api/git/commit%73", "/api/git;x=1/commits")) {
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("GET", uri, null), unauth, new Object())).as("anon " + uri).isFalse();
            verify(unauth).setStatus(401);

            HttpServletResponse forbidden = response();
            assertThat(interceptor.preHandle(request("GET", uri, member), forbidden, new Object())).as("member " + uri).isFalse();
            verify(forbidden).setStatus(403);

            assertThat(interceptor.preHandle(request("GET", uri, admin), response(), new Object())).as("admin " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("401 / 403 响应按 UTF-8 写出：中文提示不能变成问号")
    void errorResponsesAreWrittenAsUtf8() throws Exception {
        // 未登录 → 401（待办同步是登录即可的写操作）；成员 → 403（用户列表是仅管理员的读）。
        // 原来两条都用 /api/workbench/items/sync：拍板（2026-12-19）之后成员也能进，这条路径不再产出 403
        record Case(SecurityContext ctx, String method, String uri, String expected) {}
        for (Case c : List.of(
                new Case(null, "POST", "/api/workbench/items/sync", "请先登录后再执行此操作"),
                new Case(new SecurityContext("alice", "MEMBER"), "GET", "/api/users", "仅管理员可执行此操作"))) {
            // MockHttpServletResponse 默认就是 UTF-8，复现不了 Tomcat 按 ISO-8859-1 写出的乱码（真机是一串 ?）；
            // 所以先用 mock 核对拦截器确实在 getWriter() 之前显式声明了编码
            HttpServletResponse mocked = response();
            assertThat(interceptor.preHandle(request(c.method(), c.uri(), c.ctx()), mocked, new Object()))
                    .as("%s %s ctx=%s", c.method(), c.uri(), c.ctx()).isFalse();
            InOrder order = inOrder(mocked);
            order.verify(mocked).setCharacterEncoding("UTF-8");
            order.verify(mocked).getWriter();

            MockHttpServletResponse resp = new MockHttpServletResponse();
            assertThat(interceptor.preHandle(request(c.method(), c.uri(), c.ctx()), resp, new Object())).isFalse();
            assertThat(resp.getCharacterEncoding()).isEqualTo("UTF-8");
            assertThat(resp.getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
            assertThat(resp.getContentAsString(StandardCharsets.UTF_8)).as("ctx=%s", c.ctx()).contains(c.expected());
        }
    }

    @Test
    @DisplayName("登录即可进入的写操作（项目成员管理）：带参数或编码的写法同样交给控制器裁决；其余项目写操作成员仍是 403")
    void controllerDecidedEndpointsAreRecognisedOnEverySpelling() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String uri : List.of("/api/team/projects/7/members", "/api/team/projects;x=1/7/members")) {
            assertThat(interceptor.preHandle(request("POST", uri, member), response(), new Object())).as(uri).isTrue();
        }

        for (String uri : List.of("/api/team/projects", "/api/team/projects/7", "/api/team/projects/7/members/../roles",
                "/api/team/projects;x=1")) {
            HttpServletResponse resp = response();
            assertThat(interceptor.preHandle(request("POST", uri, member), resp, new Object())).as(uri).isFalse();
            verify(resp).setStatus(403);
        }
    }

    @Test
    @DisplayName("成员申请入项目（POST …/apply）登录即可进入（v7.0 M1），其余 apply 变体成员仍是 403")
    void applyEndpointIsControllerDecided() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        assertThat(interceptor.preHandle(request("POST", "/api/team/projects/7/apply", member), response(), new Object()))
                .isTrue();
        assertThat(interceptor.preHandle(request("POST", "/api/team/projects;x=1/7/apply", member), response(), new Object()))
                .isTrue();
        // /api/team/projects/apply = projectId「apply」的申请，同样交控制器（控制器按项目不存在 404）
        assertThat(interceptor.preHandle(request("POST", "/api/team/projects/apply", member), response(), new Object()))
                .isTrue();

        for (String uri : List.of("/api/team/projects/7/apply/extra", "/api/team/projects/7/applied")) {
            HttpServletResponse resp = response();
            assertThat(interceptor.preHandle(request("POST", uri, member), resp, new Object())).as(uri).isFalse();
            verify(resp).setStatus(403);
        }
    }

    @Test
    @DisplayName("issue 写操作（…/issues/**）登录即可进入（v7.0 M1.3），由 IssueController 裁决")
    void issueEndpointsAreControllerDecided() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String uri : List.of(
                "/api/team/projects/7/issues",
                "/api/team/projects/7/issues/12",
                "/api/team/projects/7/issues/12/status",
                "/api/team/projects/7/issues/12/assignee",
                "/api/team/projects/7/issues/12/labels",
                "/api/team/projects/7/issues/columns",
                "/api/team/projects/7/issues/labels")) {
            String method = uri.endsWith("columns") || uri.endsWith("issues") || uri.endsWith("labels")
                    ? "POST" : "PUT";
            assertThat(interceptor.preHandle(request(method, uri, member), response(), new Object()))
                    .as(method + " " + uri).isTrue();
        }
    }

    @Test
    @DisplayName("2026-12-17 拍板：分析类发起/交互接口（/api/ram/**、/api/merge-analysis/sessions）登录即可进入，匿名仍 401")
    void analysisEndpointsAreMemberAccessible() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String uri : List.of(
                "/api/ram/sessions",
                "/api/ram/sessions/s1/clarify",
                "/api/ram/sessions/s1/confirm",
                "/api/ram/sessions;x=1/s1/abort",
                "/api/merge-analysis/sessions",
                "/api/merge-analysis/sessions;x=1")) {
            assertThat(interceptor.preHandle(request("POST", uri, member), response(), new Object()))
                    .as("member POST " + uri).isTrue();
            HttpServletResponse unauth = response();
            assertThat(interceptor.preHandle(request("POST", uri, null), unauth, new Object()))
                    .as("anon POST " + uri).isFalse();
            verify(unauth).setStatus(401);
        }
        // 合入分析其它写操作不在白名单内，仍只有管理员
        HttpServletResponse forbidden = response();
        assertThat(interceptor.preHandle(request("POST", "/api/merge-analysis/queue", member), forbidden, new Object()))
                .isFalse();
        verify(forbidden).setStatus(403);
    }

    @Test
    @DisplayName("保存视图（/api/team/views/**）写操作登录即可进入（v7.0 M1.6），owner 隔离在控制器")
    void savedViewEndpointsAreControllerDecided() throws Exception {
        SecurityContext member = new SecurityContext("alice", "MEMBER");
        for (String[] req : List.of(
                new String[]{"POST", "/api/team/views"},
                new String[]{"PUT", "/api/team/views/1"},
                new String[]{"DELETE", "/api/team/views/1"})) {
            assertThat(interceptor.preHandle(request(req[0], req[1], member), response(), new Object()))
                    .as(req[0] + " " + req[1]).isTrue();
        }
    }

    @Test
    @DisplayName("REL-5：可观测面 /actuator/metrics、/actuator/prometheus 仅管理员可读；/actuator/health 保持匿名")
    void actuatorMetricsAreAdminOnlyAndHealthStaysAnonymous() throws Exception {
        // /actuator/health 匿名放行（看门狗与探针依赖）
        assertThat(interceptor.preHandle(request("GET", "/actuator/health", null), response(), new Object())).isTrue();
        // metrics/prometheus：匿名 401，成员 403，管理员 200
        for (String uri : List.of("/actuator/metrics", "/actuator/metrics/hisi.kg.queue.depth", "/actuator/prometheus")) {
            HttpServletResponse anon = response();
            assertThat(interceptor.preHandle(request("GET", uri, null), anon, new Object())).as("anon " + uri).isFalse();
            verify(anon).setStatus(401);
            HttpServletResponse memberResp = response();
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("alice", "MEMBER")), memberResp, new Object()))
                    .as("member " + uri).isFalse();
            verify(memberResp).setStatus(403);
            assertThat(interceptor.preHandle(request("GET", uri, new SecurityContext("root", "ADMIN")), response(), new Object()))
                    .as("admin " + uri).isTrue();
        }
    }
}
