package com.huawei.hisi.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mcp.McpReadOnlyFaceConfig;
import com.huawei.hisi.mcp.McpRequestContext;
import com.huawei.hisi.mcp.McpSourceClassifier;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * v6.0 2.2：/mcp 三态门卫——回环走全量面（行为不变）、内网转发到只读端点并写审计、其余 403。
 */
class McpEndpointFilterTest {

    private static final String LOOPBACK = "127.0.0.1";
    private static final String INTRANET = "10.1.2.3";
    private static final String PUBLIC = "203.0.113.5";

    private final McpRequestContext requestContext = new McpRequestContext();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(McpEndpointFilter.class);
    /** 转发时传给 RequestDispatcher 的 (请求, 响应)。 */
    private final HttpServletRequest[] forwarded = new HttpServletRequest[2];
    private final HttpServletResponse[] forwardedResponse = new HttpServletResponse[1];

    private McpEndpointFilter filter;
    private MockHttpServletResponse response;
    private MockFilterChain chain;

    @BeforeEach
    void setUp() {
        filter = new McpEndpointFilter(requestContext,
                new McpSourceClassifier(List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"),
                        List.of("127.0.0.0/8", "::1")),
                new ObjectMapper());
        response = new MockHttpServletResponse();
        chain = new MockFilterChain();
        logger.addAppender(appender);
        appender.start();
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    private MockHttpServletRequest request(String method, String uri, String remote) throws Exception {
        MockHttpServletRequest real = new MockHttpServletRequest(method, uri);
        real.setRemoteAddr(remote);
        MockHttpServletRequest request = spy(real);
        // getRequestDispatcher 拿到的是转发器；转发的 (请求, 响应) 在 dispatcher.forward(...) 上
        RequestDispatcher dispatcher = mock(RequestDispatcher.class);
        doReturn(dispatcher).when(request).getRequestDispatcher(McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT);
        doAnswer(inv -> {
            forwarded[0] = inv.getArgument(0);
            forwardedResponse[0] = inv.getArgument(1);
            return null;
        }).when(dispatcher).forward(any(), any());
        return request;
    }

    private static void jsonRpc(MockHttpServletRequest request, String body) {
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
    }

    private List<String> auditLines() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private void run(MockHttpServletRequest request) throws Exception {
        filter.doFilterInternal(request, response, chain);
    }

    @Test
    void otherPathsPassThroughUntouched() throws Exception {
        MockHttpServletRequest request = request("POST", "/api/team/projects", PUBLIC);

        run(request);

        assertSame(request, chain.getRequest(), "非 MCP 路径原样放行");
        assertEquals(200, response.getStatus());
        assertEquals(List.of(), auditLines());
    }

    @Test
    void loopbackKeepsTheFullFaceAndStillBindsTheToken() throws Exception {
        MockHttpServletRequest request = request("POST", McpEndpointFilter.FULL_ENDPOINT, LOOPBACK);
        request.addHeader("Mcp-Session-Id", "s1");
        request.addHeader(McpEndpointFilter.TOKEN_HEADER, "user-token");
        jsonRpc(request, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"act_start_status\"}}");

        run(request);

        assertSame(request, chain.getRequest(), "回环请求不包装、不转发，原样进全量面");
        assertEquals("user-token", requestContext.token("s1"));
        assertEquals(List.of(), auditLines(), "全量面不写审计，行为与改造前一致");
    }

    @Test
    void loopbackIpv6IsStillTheFullFace() throws Exception {
        run(request("POST", McpEndpointFilter.FULL_ENDPOINT, "0:0:0:0:0:0:0:1"));

        assertNotNull(chain.getRequest());
        assertNull(forwarded[0]);
    }

    @Test
    void intranetIsForwardedToTheReadOnlyEndpointWithAReReadableBody() throws Exception {
        MockHttpServletRequest request = request("POST", McpEndpointFilter.FULL_ENDPOINT, INTRANET);
        request.addHeader("Mcp-Session-Id", "s2");
        request.addHeader(McpEndpointFilter.TOKEN_HEADER, "should-not-be-bound");
        String body = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"kg_status\","
                + "\"arguments\":{\"projectPaths\":[\"D:/p\"]}}}";
        jsonRpc(request, body);

        run(request);

        assertNull(chain.getRequest(), "内网请求不进全量面");
        assertNotNull(forwarded[0]);
        assertSame(response, forwardedResponse[0]);
        byte[] first = forwarded[0].getInputStream().readAllBytes();
        byte[] second = forwarded[0].getInputStream().readAllBytes();
        assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), first, "审计读过一遍后，只读服务端仍能读到完整请求体");
        assertArrayEquals(first, second, "而且可以再读");
        assertEquals(body.length(), forwarded[0].getContentLengthLong());
        assertEquals("application/json", forwarded[0].getContentType());
        assertNull(requestContext.token("s2"), "内网面不验用户令牌");
        assertEquals(List.of("[McpAudit] face=readonly src=10.1.2.3 session=s2 method=tools/call tool=kg_status"), auditLines());
    }

    @Test
    void auditNamesTheToolForEveryMessageOfABatchAndFallsBackToTheHttpVerbOtherwise() throws Exception {
        MockHttpServletRequest batch = request("POST", McpEndpointFilter.FULL_ENDPOINT, "192.168.0.7");
        batch.addHeader("Mcp-Session-Id", "s3");
        jsonRpc(batch, "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}},"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"act_start_analysis\"}},"
                + "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}]");
        run(batch);
        assertEquals(List.of(
                "[McpAudit] face=readonly src=192.168.0.7 session=s3 method=initialize tool=-",
                "[McpAudit] face=readonly src=192.168.0.7 session=s3 method=tools/call tool=act_start_analysis",
                "[McpAudit] face=readonly src=192.168.0.7 session=s3 method=notifications/initialized tool=-"), auditLines());

        appender.list.clear();
        MockHttpServletRequest stream = request("GET", McpEndpointFilter.FULL_ENDPOINT, "192.168.0.7");
        stream.addHeader("Mcp-Session-Id", "s3");
        run(stream);
        assertEquals(List.of("[McpAudit] face=readonly src=192.168.0.7 session=s3 method=GET(http) tool=-"), auditLines());
        assertNotNull(forwarded[0], "SSE 流也转到只读端点");

        appender.list.clear();
        run(request("DELETE", McpEndpointFilter.FULL_ENDPOINT, "192.168.0.7"));
        assertEquals(List.of("[McpAudit] face=readonly src=192.168.0.7 session=null method=DELETE(http) tool=-"), auditLines());
    }

    @Test
    void intranetReachesTheReadOnlyEndpointDirectlyWithoutForwarding() throws Exception {
        MockHttpServletRequest request = request("POST", McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT, INTRANET);
        jsonRpc(request, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        run(request);

        assertNotNull(chain.getRequest(), "直连只读端点：不再转发，直接进只读服务端");
        assertNull(forwarded[0]);
        assertNotNull(chain.getRequest().getInputStream());
        assertEquals(List.of("[McpAudit] face=readonly src=10.1.2.3 session=null method=tools/list tool=-"), auditLines());
    }

    @Test
    void loopbackOnTheReadOnlyEndpointOnlyGetsTheReadOnlyFace() throws Exception {
        MockHttpServletRequest request = request("POST", McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT, LOOPBACK);
        request.addHeader("Mcp-Session-Id", "s9");
        request.addHeader(McpEndpointFilter.TOKEN_HEADER, "tok");
        jsonRpc(request, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");

        run(request);

        assertNotNull(chain.getRequest(), "回环直连只读端点：原样进只读服务端，不转回全量面");
        assertNull(forwarded[0]);
        assertNull(requestContext.token("s9"), "只读面不绑定用户令牌");
        assertEquals(List.of(), auditLines());
    }

    @Test
    void sourcesOutsideLoopbackAndIntranetAreRejectedOnBothEndpoints() throws Exception {
        for (String uri : List.of(McpEndpointFilter.FULL_ENDPOINT, McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT)) {
            for (String remote : List.of(PUBLIC, "7.247.46.188", "169.254.1.1", "not-an-address")) {
                response = new MockHttpServletResponse();
                chain = new MockFilterChain();
                run(request("POST", uri, remote));

                assertEquals(403, response.getStatus(), remote + " " + uri);
                assertEquals("MCP endpoint is not available from this address", response.getContentAsString());
                assertNull(chain.getRequest());
                assertNull(forwarded[0]);
            }
        }
        List<String> lines = auditLines();
        assertEquals(8, lines.size(), "每次拒绝都留一行");
        assertTrue(lines.stream().allMatch(l -> l.startsWith("[McpAudit] face=rejected src=")), lines.toString());
    }

    @Test
    void forwardedHeaderCountsOnlyWhenItComesFromATrustedProxy() throws Exception {
        // 回环上的反代说客户端是公网地址 → 拒绝
        MockHttpServletRequest proxiedPublic = request("POST", McpEndpointFilter.FULL_ENDPOINT, LOOPBACK);
        proxiedPublic.addHeader("X-Forwarded-For", PUBLIC);
        run(proxiedPublic);
        assertEquals(403, response.getStatus());

        // 回环上的反代说客户端是内网地址 → 只读面，审计里记的是客户端地址而不是反代地址
        response = new MockHttpServletResponse();
        MockHttpServletRequest proxiedIntranet = request("POST", McpEndpointFilter.FULL_ENDPOINT, LOOPBACK);
        proxiedIntranet.addHeader("X-Forwarded-For", "198.51.100.7, " + INTRANET);
        run(proxiedIntranet);
        assertNull(chain.getRequest());
        assertNotNull(forwarded[0]);
        assertEquals("[McpAudit] face=readonly src=10.1.2.3 session=null method=POST(http) tool=-",
                auditLines().get(auditLines().size() - 1));

        // 内网机器伪造「我是回环」→ 转发头被忽略，仍是只读面
        forwarded[0] = null;
        MockHttpServletRequest spoof = request("POST", McpEndpointFilter.FULL_ENDPOINT, INTRANET);
        spoof.addHeader("X-Forwarded-For", LOOPBACK);
        run(spoof);
        assertNull(chain.getRequest(), "伪造转发头拿不到全量面");
        assertNotNull(forwarded[0]);
    }

    @Test
    void trustedProxySayingTheClientIsLoopbackKeepsTheFullFace() throws Exception {
        MockHttpServletRequest request = request("POST", McpEndpointFilter.FULL_ENDPOINT, LOOPBACK);
        request.addHeader("X-Forwarded-For", LOOPBACK);

        run(request);

        assertNotNull(chain.getRequest());
        assertNull(forwarded[0]);
    }

    /** 真机实测（v6.0 T2.2）：/mcp;x=1、/m%63p 照样路由到 /mcp，门卫按原样 URI 比对时它们不经判定直达全量面。 */
    @Test
    void uriVariantsOfTheEndpointsAreGatedLikeTheEndpoints() throws Exception {
        // 内网经 /mcp;x=1 进来：同样只拿只读面
        MockHttpServletRequest intranetVariant = request("POST", "/mcp;x=1", INTRANET);
        jsonRpc(intranetVariant, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
        run(intranetVariant);
        assertNull(chain.getRequest(), "变体写法不能绕过判定进全量面");
        assertNotNull(forwarded[0]);

        // 该被拒的来源经各种变体进来：一律 403
        for (String uri : List.of("/mcp;x=1", "/m%63p", "/mcp;x=1;y=2", "/mcp/", "/mcp-readonly;x=1")) {
            response = new MockHttpServletResponse();
            chain = new MockFilterChain();
            run(request("POST", uri, PUBLIC));
            assertEquals(403, response.getStatus(), uri);
            assertNull(chain.getRequest(), uri);
        }
        assertTrue(auditLines().contains("[McpAudit] face=rejected src=" + PUBLIC + " uri=/mcp;x=1 peer=" + PUBLIC),
                "拒绝的审计行记的是请求行里的原样 URI: " + auditLines());

        // 回环经 /mcp;x=1 进来：仍按全量面处理，令牌照常按会话绑定
        response = new MockHttpServletResponse();
        chain = new MockFilterChain();
        forwarded[0] = null;
        MockHttpServletRequest loopbackVariant = request("POST", "/mcp;x=1", LOOPBACK);
        loopbackVariant.addHeader("Mcp-Session-Id", "s7");
        loopbackVariant.addHeader(McpEndpointFilter.TOKEN_HEADER, "tok-7");
        run(loopbackVariant);
        assertNotNull(chain.getRequest(), "回环的变体写法照常进全量面");
        assertNull(forwarded[0]);
        assertEquals("tok-7", requestContext.token("s7"));
    }

    @Test
    void lookalikePathsAreNotTreatedAsMcpEndpoints() throws Exception {
        for (String uri : List.of("/mcp-other", "/api/mcp", "/MCP", "/v1/traces")) {
            response = new MockHttpServletResponse();
            chain = new MockFilterChain();
            run(request("POST", uri, PUBLIC));

            assertEquals(200, response.getStatus(), uri + " 不是 MCP 端点，该被拒的来源也不在这里拒");
            assertNotNull(chain.getRequest(), uri);
        }
        assertEquals(List.of(), auditLines());
    }

    @Test
    void oversizedBodyIsForwardedUnparsed() throws Exception {
        MockHttpServletRequest request = request("POST", McpEndpointFilter.FULL_ENDPOINT, INTRANET);
        request.setContentType("application/json");
        request.setContent(new byte[(int) McpEndpointFilter.MAX_AUDIT_BODY_BYTES + 1]);

        run(request);

        assertSame(request, forwarded[0], "超过审计上限：不包装，原请求转发");
        assertEquals(List.of("[McpAudit] face=readonly src=10.1.2.3 session=null method=POST(http) tool=-"), auditLines());
    }
}
