package com.huawei.hisi.knowledgegraph.link;

import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * 跨层边落库对账：匹配结果 ≠ 写进去的结果（与 CrossServiceLinker 同一套口径）。
 */
@DisplayName("前后端跨层重连：写边对账")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class FrontendBackendLinkerTest {

    @Mock
    private FrontendBackendFactReader factReader;
    @Mock
    private Neo4jApiClientNodeRepository repo;
    @Mock
    private CrossServiceFactReader crossServiceFactReader;

    private FrontendBackendLinker linker;
    private final List<Map<String, Object>> resolvedRows = new ArrayList<>();
    private final List<Map<String, Object>> unresolvedRows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        linker = new FrontendBackendLinker(factReader, repo, crossServiceFactReader);
        when(repo.existingApiClientIds(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(factReader.callBackendStats()).thenReturn(List.of(row("count", 3L)));
        when(repo.createCallsBackendRelations(anyList())).thenAnswer(inv -> {
            List<Map<String, Object>> rows = inv.getArgument(0);
            resolvedRows.addAll(rows);
            return (long) rows.size();
        });
        when(repo.createUnresolvedCallsBackend(anyList())).thenAnswer(inv -> {
            List<Map<String, Object>> rows = inv.getArgument(0);
            unresolvedRows.addAll(rows);
            return (long) rows.size();
        });
    }

    @Test
    @DisplayName("唯一命中 → EXACT 边；多后端同路径 → 各一条 AMBIGUOUS 边；没对上的落占位边")
    void confidenceLayersPersisted() {
        when(factReader.apiClients(anyList())).thenReturn(List.of(
                client("c1", "GET", "/v2/users/${id}"),
                client("c2", "POST", "/v2/projects"),
                client("c3", "GET", "/no/where")));
        when(factReader.httpEntryPoints(anyList())).thenReturn(List.of(
                entry("b1", "GET", "/v2/users/{}", "svc-1"),
                entry("b2", "POST", "/v2/projects", "svc-1"),
                entry("b3", "POST", "/v2/projects", "svc-2")));

        FrontendBackendLinker.Result r = linker.relink(null, null);

        assertEquals(3, r.matched());
        assertEquals(1, r.unresolved());
        assertEquals(3, resolvedRows.size());
        assertEquals(1, unresolvedRows.size());
        assertEquals(1, r.byConfidence().get("EXACT"));
        assertEquals(2, r.byConfidence().get("AMBIGUOUS"));
        assertEquals(1, r.byConfidence().get("UNRESOLVED"));
        assertTrue(unresolvedRows.get(0).get("entryId").toString().startsWith("external-url:GET /no/where"));
    }

    @Test
    @DisplayName("ApiClient 节点不在图里（陈旧事实）跳过不写；写入数与预期不一致整轮失败")
    void staleClientsSkippedAndMismatchFails() {
        when(factReader.apiClients(anyList())).thenReturn(List.of(
                client("c1", "GET", "/v2/users/${id}"),
                client("c2", "GET", "/no/where")));
        when(factReader.httpEntryPoints(anyList())).thenReturn(List.of(
                entry("b1", "GET", "/v2/users/{}", "svc-1")));
        when(repo.existingApiClientIds(anyList())).thenReturn(List.of());   // c1/c2 不存在

        FrontendBackendLinker.Result r = linker.relink(List.of("C:/p/web"), null);
        assertEquals(0, r.matched());
        assertEquals(0, r.unresolved());
        assertEquals(2, r.stale());
        assertTrue(resolvedRows.isEmpty() && unresolvedRows.isEmpty());

        // 写入数对不上 → 失败
        when(repo.existingApiClientIds(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(repo.createCallsBackendRelations(anyList())).thenReturn(0L);
        assertThrows(IllegalStateException.class, () -> linker.relink(null, null));
    }

    @Test
    @DisplayName("聚合项目范围：后端入口只读范围内项目；范围外后端落 UNRESOLVED 占位边")
    void scopedRelink_restrictsEntriesAndFallsBackToUnresolved() {
        when(factReader.apiClients(List.of("C:/p/web"))).thenReturn(List.of(
                client("c1", "GET", "/v2/users/${id}")));
        // 提供方范围只含前端自己(后端不在范围内) → 入口空 → 占位边
        when(factReader.httpEntryPoints(List.of("C:/p/web"))).thenReturn(List.of());

        FrontendBackendLinker.Result r = linker.relink(List.of("C:/p/web"), List.of("C:/p/web"));

        assertEquals(0, r.matched());
        assertEquals(1, r.unresolved(), "范围外后端不匹配,落 UNRESOLVED 占位边");
        assertEquals(1, unresolvedRows.size());
    }

    private static Map<String, Object> client(String id, String method, String url) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("method", method);
        m.put("url", url);
        m.put("projectPath", "C:/p/web");
        m.put("sourceFile", "src/api/a.ts");
        return m;
    }

    private static Map<String, Object> entry(String id, String verb, String path, String service) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("entryId", id);
        m.put("httpMethod", verb);
        m.put("path", path);
        m.put("projectPath", "C:/p/backend");
        m.put("serviceName", service);
        return m;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
