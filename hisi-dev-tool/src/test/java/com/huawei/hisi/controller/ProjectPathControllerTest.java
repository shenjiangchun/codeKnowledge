package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.service.PathTranslationException;
import com.huawei.hisi.service.PathTranslationService;
import com.huawei.hisi.service.PathTranslationService.BulkResolution;
import com.huawei.hisi.service.PathTranslationService.GraphNode;
import com.huawei.hisi.service.PathTranslationService.Lookup;
import com.huawei.hisi.service.PathTranslationService.Resolution;
import com.huawei.hisi.service.ProjectAccessService.Caller;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** v6.0 2.1：路径翻译层 API 面——调用者取自 SecurityContext、业务拒绝带 code、查询串只解码一次。 */
class ProjectPathControllerTest {

    private static final String LOOKUP = "/api/team/projects/p1/graph/file";
    private static final String RESOLVE = "/api/team/projects/p1/paths/resolve";

    private PathTranslationService service;
    private ProjectPathController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        service = mock(PathTranslationService.class);
        controller = new ProjectPathController(service);
        request = mock(HttpServletRequest.class);
    }

    @Test
    void callerIsTakenFromTheSecurityContext() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext("root", "ADMIN"));
        when(service.lookupFile(new Caller("root", true), "p1", "a.java"))
                .thenReturn(new Lookup("p1", "a.java", false, "NOT_INDEXED", "图谱未收录该路径", List.of()));

        ApiResponse<Lookup> response = controller.lookupFile(request, "p1", "a.java");

        assertEquals(200, response.getCode());
        assertEquals("a.java", response.getData().relativePath());
        assertEquals("图谱未收录该路径", response.getData().message());
    }

    @Test
    void memberKeepsNonAdminFlag() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext("alice", "MEMBER"));
        when(service.resolve(new Caller("alice", false), "p1", List.of("a.java")))
                .thenReturn(new BulkResolution("p1", List.of(new Resolution("a.java", "a.java", true)), List.of("a.java")));

        ApiResponse<BulkResolution> response = controller.resolve(request, "p1", List.of("a.java"));

        assertEquals(200, response.getCode());
        assertEquals(List.of("a.java"), response.getData().distinctPaths());
        assertTrue(response.getData().resolutions().get(0).indexed());
    }

    @Test
    void missingSecurityContextYieldsAnonymousCaller() {
        when(service.lookupFile(isNull(), eq("p1"), eq("a.java")))
                .thenReturn(new Lookup("p1", "a.java", false, "NOT_INDEXED", "图谱未收录该路径", List.of()));

        controller.lookupFile(request, "p1", "a.java");

        verify(service).lookupFile(null, "p1", "a.java");
    }

    @Test
    void businessRejectsKeepTheirCodeAndMessage() {
        when(request.getAttribute(SecurityContext.ATTR_NAME)).thenReturn(new SecurityContext("bob", "MEMBER"));
        when(service.lookupFile(any(), eq("p1"), eq("../x")))
                .thenThrow(new PathTranslationException(400, "路径不能含 ..：../x"));
        when(service.lookupFile(any(), eq("p1"), eq("a.java")))
                .thenThrow(new PathTranslationException(403, "不是该项目成员，无权访问"));
        when(service.resolve(any(), eq("p1"), any()))
                .thenThrow(new PathTranslationException(404, "项目不存在"));

        ApiResponse<Lookup> badPath = controller.lookupFile(request, "p1", "../x");
        ApiResponse<Lookup> forbidden = controller.lookupFile(request, "p1", "a.java");
        ApiResponse<BulkResolution> missing = controller.resolve(request, "p1", List.of("a.java"));

        assertEquals(400, badPath.getCode());
        assertEquals("路径不能含 ..：../x", badPath.getMessage());
        assertNull(badPath.getData());
        assertEquals(403, forbidden.getCode());
        assertEquals(404, missing.getCode());
    }

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static JsonNode body(MvcResult result) throws Exception {
        return new ObjectMapper().readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    /**
     * 清单 2 的 HTTP 面：中文与空格经参数绑定和 JSON 序列化原样往返。
     * URL 解码本身在真机 E2E 的 Tomcat 上验——MockMvc 会把已编码的查询串再编一次，这里测不出真实行为。
     */
    @Test
    void cjkAndSpaceSurviveBindingAndJsonSerialization() throws Exception {
        String cjk = "src/main/java/服务/订单 服务.java";
        when(service.lookupFile(isNull(), eq("p1"), eq(cjk))).thenReturn(new Lookup("p1", cjk, true, "INDEXED", null,
                List.of(new GraphNode("Class", "com.x.服务.订单 服务", cjk, 1, 2))));

        MvcResult result = mvc().perform(get(LOOKUP).param("path", cjk))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode json = body(result);
        assertEquals(200, json.get("code").asInt());
        assertEquals(cjk, json.get("data").get("relativePath").asText());
        assertEquals(cjk, json.get("data").get("nodes").get(0).get("relativePath").asText());
        assertEquals("com.x.服务.订单 服务", json.get("data").get("nodes").get(0).get("name").asText());
        assertEquals(1, json.get("data").get("nodes").get(0).get("startLine").asInt());
        verify(service).lookupFile(null, "p1", cjk);
    }

    @Test
    void repeatedPathParamsBindToOneList() throws Exception {
        when(service.resolve(isNull(), eq("p1"), eq(List.of("src/main/java/com/x/Foo.java", "src\\main\\java\\com\\X\\foo.JAVA"))))
                .thenReturn(new BulkResolution("p1",
                        List.of(new Resolution("src/main/java/com/x/Foo.java", "src/main/java/com/x/Foo.java", true),
                                new Resolution("src\\main\\java\\com\\X\\foo.JAVA", "src/main/java/com/x/Foo.java", true)),
                        List.of("src/main/java/com/x/Foo.java")));

        MvcResult result = mvc().perform(get(RESOLVE)
                        .param("path", "src/main/java/com/x/Foo.java")
                        .param("path", "src\\main\\java\\com\\X\\foo.JAVA"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode json = body(result);
        assertEquals(2, json.get("data").get("resolutions").size());
        assertEquals(1, json.get("data").get("distinctPaths").size());
    }

    @Test
    void businessRejectIsHttp200WithBodyCode() throws Exception {
        when(service.lookupFile(isNull(), eq("p1"), eq("../x")))
                .thenThrow(new PathTranslationException(400, "路径不能含 ..：../x"));

        MvcResult result = mvc().perform(get(LOOKUP).param("path", "../x")).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        assertEquals(400, body(result).get("code").asInt());
        assertEquals("路径不能含 ..：../x", body(result).get("message").asText());
    }

    @Test
    void missingPathParameterIsARealBadRequest() throws Exception {
        mvc().perform(get(LOOKUP)).andExpect(status().isBadRequest());
    }
}
