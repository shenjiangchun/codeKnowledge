package com.huawei.hisi.config;

import com.huawei.hisi.mcp.McpReadOnlyFaceConfig;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.PathContainer;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * v6.0 2.2：端点门卫比对用的路由路径——{@code /mcp;x=1}、{@code /m%63p} 这类写法必须与 {@code /mcp} 认成同一个端点
 * （真机实测：它们照样路由到 /mcp，原样比对 getRequestURI() 会被绕过）。
 */
class RoutePathsTest {

    private static final PathPatternParser PARSER = new PathPatternParser();

    private static MockHttpServletRequest request(String uri) {
        return request(uri, "");
    }

    private static MockHttpServletRequest request(String uri, String contextPath) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
        request.setContextPath(contextPath);
        return request;
    }

    private static String routePath(String uri) {
        return RoutePaths.of(request(uri));
    }

    /** 路由眼里的路径（框架的 PathPattern 就是对它匹配）。 */
    private static PathContainer routerView(String uri) {
        return ServletRequestPathUtils.parse(request(uri)).pathWithinApplication();
    }

    @Test
    void plainPathsAreReturnedAsIs() {
        assertEquals("/mcp", routePath("/mcp"));
        assertEquals("/mcp-readonly", routePath("/mcp-readonly"));
        assertEquals("/api/team/projects/paths/resolve", routePath("/api/team/projects/paths/resolve"));
        assertEquals("", routePath("/"), "根路径");
    }

    @Test
    void pathParametersDoNotMakeADifferentEndpoint() {
        assertEquals("/mcp", routePath("/mcp;x=1"));
        assertEquals("/mcp", routePath("/mcp;"));
        assertEquals("/mcp", routePath("/mcp;x=1;y=2"));
        assertEquals("/mcp", routePath("/mcp/;x=1"));
        assertEquals("/mcp-readonly", routePath("/mcp-readonly;x=1"));
    }

    @Test
    void percentEncodedSegmentsAreDecoded() {
        assertEquals("/mcp", routePath("/m%63p"));
        assertEquals("/mcp", routePath("/%6D%63%70"));
        assertEquals("/mcp-readonly", routePath("/mcp%2Dreadonly"));

        // 编码的分号不是路径参数分隔符：路由不把它当端点，门卫也不当——两边一致
        assertFalse(PARSER.parse("/mcp-readonly").matches(routerView("/mcp-readonly%3Bx=1")));
        assertEquals("/mcp-readonly;x=1", routePath("/mcp-readonly%3Bx=1"));
    }

    @Test
    void redundantSeparatorsAndDotSegmentsAreIgnored() {
        // 路由并不路由这些写法（落到 404/401）；门卫照样认成端点——多判无害
        for (String uri : List.of("/mcp/", "//mcp", "/./mcp", "/../mcp", "/mcp/.", "/mcp//", "/x/../mcp", "/mcp/../mcp",
                "/./mcp;x=1/", "//mcp/../mcp//")) {
            assertEquals("/mcp", routePath(uri), uri);
        }
        // 按标准点段解析走：/mcp/.. 是根路径，不是端点（路由也不会把它送到端点）
        assertEquals("", routePath("/mcp/.."), "/mcp/..");
        assertEquals("/other", routePath("/mcp/../other"), "/mcp/../other");
    }

    @Test
    void contextPathIsNotPartOfTheRoutePath() {
        assertEquals("/mcp", RoutePaths.of(request("/hisi/mcp", "/hisi")));
        assertEquals("/mcp", RoutePaths.of(request("/hisi/mcp;x=1", "/hisi")));
        assertEquals("/api/team/projects", RoutePaths.of(request("/hisi/api/team/projects", "/hisi")));
        assertEquals("/hisi/mcp", routePath("/hisi/mcp"), "没有配 context path 时 /hisi/mcp 不是 MCP 端点");
    }

    @Test
    void lookalikePathsStayDistinct() {
        assertEquals("/mcp-other", routePath("/mcp-other"));
        assertEquals("/api/mcp", routePath("/api/mcp"));
        assertEquals("/mcp/other", routePath("/mcp/other"));
        assertEquals("/v1/traces", routePath("/v1/traces;x=1"), "别的端点也按同一口径归一，不是 MCP 端点");
    }

    @Test
    void routePathStaysCaseSensitiveLikeTheRouter() {
        assertEquals("/MCP", routePath("/MCP"));
        assertFalse(PARSER.parse("/mcp").matches(routerView("/MCP")), "路由本身区分大小写");
    }

    /** 路由（框架的 PathPattern）认得的每一种写法，门卫都必须认。 */
    @Test
    void gateCoversEverySpellingTheRouterWouldRouteToTheEndpoints() {
        // 参照物说的是真机上的事实：这两个写法确实会被路由到 /mcp
        assertTrue(PARSER.parse("/mcp").matches(routerView("/mcp;x=1")));
        assertTrue(PARSER.parse("/mcp").matches(routerView("/m%63p")));
        assertFalse(PARSER.parse("/mcp").matches(routerView("/mcp-other")));

        int checked = 0;
        for (String[] variant : variants(20261208L)) {
            String endpoint = variant[0];
            String uri = variant[1];
            MockHttpServletRequest request = request(uri);
            assertTrue(PARSER.parse(endpoint).matches(ServletRequestPathUtils.parse(request).pathWithinApplication()),
                    "参照物应认得这个写法，否则本用例的对照没有意义: " + uri);
            assertEquals(endpoint, RoutePaths.of(request), "路由到 " + endpoint + " 的写法必须过闸: " + uri);
            checked++;
        }
        assertTrue(checked == 2000, "变体数 " + checked);
    }

    /** 每个端点各 1000 个写法：字符随机换成百分号编码（大小写十六进制都试），大多带路径参数。 */
    private static List<String[]> variants(long seed) {
        Random random = new Random(seed);
        List<String[]> out = new ArrayList<>();
        for (String endpoint : List.of(McpEndpointFilter.FULL_ENDPOINT, McpReadOnlyFaceConfig.READ_ONLY_ENDPOINT)) {
            for (int i = 0; i < 1000; i++) {
                StringBuilder uri = new StringBuilder("/");
                for (char c : endpoint.substring(1).toCharArray()) {
                    if (c == '-' || random.nextInt(3) != 0) {
                        uri.append(c);
                    } else {
                        uri.append('%').append(String.format(random.nextBoolean() ? "%02X" : "%02x", (int) c));
                    }
                }
                if (random.nextInt(3) != 0) {
                    uri.append(";k=").append(random.nextInt(90) + 10);
                    if (random.nextBoolean()) {
                        uri.append(";p=1");
                    }
                }
                out.add(new String[]{endpoint, uri.toString()});
            }
        }
        return out;
    }
}
