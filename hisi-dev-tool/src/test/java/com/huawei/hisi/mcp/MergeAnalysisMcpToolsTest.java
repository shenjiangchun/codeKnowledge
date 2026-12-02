package com.huawei.hisi.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合入分析索引 MCP 工具的读取语义：有归档返回对应切片、失败态带回 status/rootCause、
 * 无归档回明确提示、entryId 过滤测试组。
 */
class MergeAnalysisMcpToolsTest {

    @TempDir
    Path worktree;

    private final MergeAnalysisMcpTools tools = new MergeAnalysisMcpTools(new ObjectMapper());

    private void archive(Map<String, Object> index) {
        MergeAnalysisIndex.write(worktree, 45L, index, new ObjectMapper());
    }

    private Map<String, Object> baseIndex() {
        Map<String, Object> index = new LinkedHashMap<>();
        index.put("status", "OK");
        index.put("rootCause", null);
        index.put("files", List.of(Map.of("filePath", "src/main/java/demo/A.java", "changeType", "MODIFY")));
        index.put("entries", List.of(Map.of("nodeId", "n1", "entryType", "HTTP", "httpMethod", "GET",
                "urlPattern", "/api/orders", "className", "com.a.OrderController", "methodName", "create")));
        index.put("groups", List.of(
                Map.of("name", "OrderController.create", "riskLevel", "HIGH", "coveredEntryIds", List.of("n1"),
                        "testCaseCount", 2),
                Map.of("name", "别的入口", "riskLevel", "LOW", "coveredEntryIds", List.of("n2"),
                        "testCaseCount", 1)));
        return index;
    }

    @Test
    void maDiffFilesReturnsTheFileListSlice() {
        archive(baseIndex());

        Map<String, Object> result = tools.maDiffFiles(worktree.toString(), 45L);

        assertTrue(result.get("files") instanceof List<?>);
        assertEquals("OK", result.get("status"));
        assertEquals(1, ((List<?>) result.get("files")).size());
    }

    @Test
    void maImpactEntriesReturnsTheEntrySlice() {
        archive(baseIndex());

        Map<String, Object> result = tools.maImpactEntries(worktree.toString(), 45L);

        List<?> entries = (List<?>) result.get("entries");
        assertEquals(1, entries.size());
        assertEquals("/api/orders", ((Map<?, ?>) entries.get(0)).get("urlPattern"));
    }

    @Test
    void maTestScopeFiltersByEntryId() {
        archive(baseIndex());

        Map<String, Object> all = tools.maTestScope(worktree.toString(), 45L, null);
        assertEquals(2, ((List<?>) all.get("groups")).size());

        Map<String, Object> filtered = tools.maTestScope(worktree.toString(), 45L, "n1");
        List<?> groups = (List<?>) filtered.get("groups");
        assertEquals(1, groups.size());
        assertEquals("OrderController.create", ((Map<?, ?>) groups.get(0)).get("name"));
    }

    @Test
    void failedArchiveCarriesStatusAndRootCause() {
        Map<String, Object> index = baseIndex();
        index.put("status", "FAILED");
        index.put("rootCause", "合入分析超时（超过 240 秒）");
        index.put("fallback", "model");
        index.put("entries", List.of());
        index.put("groups", List.of());
        archive(index);

        Map<String, Object> result = tools.maImpactEntries(worktree.toString(), 45L);

        assertEquals("FAILED", result.get("status"));
        assertEquals("合入分析超时（超过 240 秒）", result.get("rootCause"));
        assertTrue(((List<?>) result.get("entries")).isEmpty());
    }

    @Test
    void missingArchiveReturnsAnExplicitHint() {
        Map<String, Object> result = tools.maTestScope(worktree.toString(), 45L, null);

        assertTrue(result.containsKey("error"));
        assertTrue(String.valueOf(result.get("error")).contains("没有合入分析归档文件"));
    }
}
