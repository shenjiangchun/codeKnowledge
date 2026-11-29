package com.huawei.hisi.knowledgegraph.link;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 前端 → 后端跨层匹配的边界：精确唯一 / 多后端同路径 AMBIGUOUS / 前缀差异 INFERRED / 没对上。
 */
@DisplayName("前后端跨层匹配：分层置信度")
class FrontendBackendMatcherTest {

    static FrontendBackendMatcher.Entry entry(String id, String verb, String path, String project, String service) {
        return new FrontendBackendMatcher.Entry(id, verb, path, project, service);
    }

    static FrontendBackendMatcher.Client client(String id, String method, String url) {
        return new FrontendBackendMatcher.Client(id, method, url, "C:/p/web", "src/api/a.ts");
    }

    @Test
    @DisplayName("动词 + 路径模板全库唯一 → EXACT；路径参数 {id} 与 ${id} 归一后相等")
    void exactUnique() {
        var entries = List.of(
                entry("b1", "GET", "/v2/users/{}", "C:/p/backend1", "svc-1"),
                entry("b2", "GET", "/v2/orders", "C:/p/backend2", "svc-2"));
        var out = FrontendBackendMatcher.match(
                List.of(client("c1", "GET", "/v2/users/${id}")), entries);
        assertEquals(1, out.matches().size());
        assertEquals(FrontendBackendMatcher.EXACT, out.matches().get(0).confidence());
        assertEquals("b1", out.matches().get(0).entryId());
        assertEquals("svc-1", out.matches().get(0).targetService());
        assertEquals(1, out.hitCountPerClient()[0]);
    }

    @Test
    @DisplayName("多个后端同一路径 → 全部落库标 AMBIGUOUS，不替用户挑")
    void ambiguousWhenMultipleBackendsSharePath() {
        var entries = List.of(
                entry("b1", "POST", "/v2/projects", "C:/p/backend1", "svc-1"),
                entry("b2", "POST", "/v2/projects", "C:/p/backend2", "svc-2"));
        var out = FrontendBackendMatcher.match(
                List.of(client("c1", "POST", "/v2/projects")), entries);
        assertEquals(2, out.matches().size());
        assertTrue(out.matches().stream().allMatch(m -> FrontendBackendMatcher.AMBIGUOUS.equals(m.confidence())));
        assertTrue(out.matches().get(0).evidence().contains("ambiguous"));
    }

    @Test
    @DisplayName("后端多一段 context-path（网关前缀）→ 后缀逐段相等唯一命中按 INFERRED；前端多 /api 前缀已被归一化，直接 EXACT")
    void prefixDiffInferred() {
        var entries = List.of(
                entry("b1", "GET", "/uc/v2/knowledge-graph/projects", "C:/p/backend1", "svc-1"),
                entry("b2", "GET", "/v2/other", "C:/p/backend2", "svc-2"));
        // 前端 /api 前缀归一化后与后端完全相等 → EXACT
        var exact = FrontendBackendMatcher.match(
                List.of(client("c0", "GET", "/api/uc/v2/knowledge-graph/projects")), entries);
        assertEquals(1, exact.matches().size());
        assertEquals(FrontendBackendMatcher.EXACT, exact.matches().get(0).confidence());

        // 前端缺了 context-path 一段 → 后缀逐段相等 → INFERRED
        var out = FrontendBackendMatcher.match(
                List.of(client("c1", "GET", "/v2/knowledge-graph/projects")), entries);
        assertEquals(1, out.matches().size());
        assertEquals(FrontendBackendMatcher.INFERRED, out.matches().get(0).confidence());
        assertEquals("b1", out.matches().get(0).entryId());
        assertTrue(out.matches().get(0).evidence().contains("path-suffix"));
    }

    @Test
    @DisplayName("后缀容忍也命中多个 → AMBIGUOUS；没对上 → 0 命中（调用方落占位边）")
    void tolerantAmbiguousAndUnresolved() {
        var entries = List.of(
                entry("b1", "GET", "/svc-a/v2/x", "C:/p/backend1", "svc-1"),
                entry("b2", "GET", "/svc-b/v2/x", "C:/p/backend2", "svc-2"));
        var out = FrontendBackendMatcher.match(
                List.of(client("c1", "GET", "/v2/x"), client("c2", "GET", "/nothing/here")), entries);
        assertEquals(2, out.matches().size());
        assertTrue(out.matches().stream().allMatch(m -> FrontendBackendMatcher.AMBIGUOUS.equals(m.confidence())));
        assertEquals(2, out.hitCountPerClient()[0]);
        assertEquals(0, out.hitCountPerClient()[1]);
    }

    @Test
    @DisplayName("动词不同不匹配（同路径 GET vs POST）")
    void verbMismatchDoesNotMatch() {
        var entries = List.of(entry("b1", "POST", "/v2/users", "C:/p/backend1", "svc-1"));
        var out = FrontendBackendMatcher.match(
                List.of(client("c1", "GET", "/v2/users")), entries);
        assertEquals(0, out.matches().size());
        assertEquals(0, out.hitCountPerClient()[0]);
    }
}
