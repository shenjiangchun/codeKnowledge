package com.huawei.hisi.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisIndex;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 进程内 MCP 的合入分析索引工具（3 个）：修复流 E2E 阶段把合入分析结果归档成索引文件
 * （{@link MergeAnalysisIndex#file}），agent 按需取明细——防止把全量影响面/测试范围塞进提示词，
 * 也防止内联管道单点异常中断修复流。
 *
 * <p>不参与范围控制：参数直接给 worktree + runId，归档文件在 worktree 内；没有归档时回明确提示
 * （该运行还没跑到 E2E 的合入分析，或归档被清理），不抛错。</p>
 */
@Component
public class MergeAnalysisMcpTools {

    private final ObjectMapper objectMapper;

    public MergeAnalysisMcpTools(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    private record Archive(JsonNode root, String error) {
    }

    private Archive archive(String worktree, long runId) {
        if (worktree == null || worktree.isBlank()) {
            return new Archive(null, "缺少 worktree 路径");
        }
        Path file = MergeAnalysisIndex.file(Path.of(worktree), runId);
        if (!Files.isRegularFile(file)) {
            return new Archive(null, "没有合入分析归档文件 " + file
                    + "：该运行还没跑到 E2E 阶段的合入分析，或归档已被清理");
        }
        try {
            return new Archive(objectMapper.readTree(file.toFile()), null);
        } catch (Exception e) {
            return new Archive(null, "合入分析归档读取失败：" + e.getMessage());
        }
    }

    /** 把归档里的某个切片转成普通 Map/List（框架按应用 ObjectMapper 序列化回给 agent）。 */
    private Object slice(Archive archive, String field) {
        JsonNode node = archive.root().path(field);
        if (node.isMissingNode() || node.isNull()) {
            return Map.of();
        }
        return objectMapper.convertValue(node, Object.class);
    }

    private static Map<String, Object> ok(String field, Object data, String status, String rootCause) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(field, data);
        if (status != null) {
            out.put("status", status);
        }
        if (rootCause != null) {
            out.put("rootCause", rootCause);
        }
        return out;
    }

    private static Map<String, Object> fail(String message) {
        return Map.of("error", message);
    }

    // ==================== ma_diff_files ====================

    @McpTool(name = "ma_diff_files",
            description = "合入分析的变更文件清单：修复分支工作区 diff 里改动了哪些文件（含未跟踪的新文件），"
                    + "按需查看，不全量塞提示词。需要 worktree 路径与运行 id。")
    public Map<String, Object> maDiffFiles(
            @McpToolParam(description = "修复 worktree 的绝对路径（运行监视器里能看到）", required = true) String worktree,
            @McpToolParam(description = "修复运行 id（运行监视器里的运行号）", required = true) long runId) {
        Archive archive = archive(worktree, runId);
        if (archive.error() != null) {
            return fail(archive.error());
        }
        return ok("files", slice(archive, "files"), archive.root().path("status").asText(null),
                archive.root().path("rootCause").asText(null));
    }

    // ==================== ma_impact_entries ====================

    @McpTool(name = "ma_impact_entries",
            description = "合入分析的影响面索引：修复改动影响到的入口点（HTTP/Feign/MQ，含动词、路径模板、"
                    + "所属服务、是否跨服务）。失败时返回空列表并带 status/rootCause，可按需查看。")
    public Map<String, Object> maImpactEntries(
            @McpToolParam(description = "修复 worktree 的绝对路径", required = true) String worktree,
            @McpToolParam(description = "修复运行 id", required = true) long runId) {
        Archive archive = archive(worktree, runId);
        if (archive.error() != null) {
            return fail(archive.error());
        }
        return ok("entries", slice(archive, "entries"), archive.root().path("status").asText(null),
                archive.root().path("rootCause").asText(null));
    }

    // ==================== ma_test_scope ====================

    @McpTool(name = "ma_test_scope",
            description = "合入分析的测试范围明细：按受影响入口生成的测试组与具体测试用例。"
                    + "传 entryId 时只回覆盖该入口的测试组。失败时返回空列表并带 status/rootCause。")
    public Map<String, Object> maTestScope(
            @McpToolParam(description = "修复 worktree 的绝对路径", required = true) String worktree,
            @McpToolParam(description = "修复运行 id", required = true) long runId,
            @McpToolParam(description = "只看覆盖某个入口的测试组（入口 nodeId，来自 ma_impact_entries）", required = false) String entryId) {
        Archive archive = archive(worktree, runId);
        if (archive.error() != null) {
            return fail(archive.error());
        }
        Object groups = slice(archive, "groups");
        if (entryId != null && !entryId.isBlank() && groups instanceof List<?> list) {
            List<Object> filtered = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> group && group.get("coveredEntryIds") instanceof List<?> ids
                        && ids.contains(entryId)) {
                    filtered.add(item);
                }
            }
            groups = filtered;
        }
        return ok("groups", groups, archive.root().path("status").asText(null),
                archive.root().path("rootCause").asText(null));
    }
}
