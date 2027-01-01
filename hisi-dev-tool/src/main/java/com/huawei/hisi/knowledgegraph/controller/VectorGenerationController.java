package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.model.VectorGenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.knowledgegraph.service.VectorGenerationService;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.huawei.hisi.v8.V8Identity;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Arrays;

/**
 * 向量生成状态 API 控制器
 * Uses unified GenerationTaskRepository with task_type = "VECTOR".
 */
@RestController
@RequestMapping("/api/vector-generation")
@Slf4j
@RequiredArgsConstructor
public class VectorGenerationController {

    private static final String TASK_TYPE = "VECTOR";

    private final GenerationTaskRepository taskRepository;
    private final VectorGenerationService vectorGenerationService;
    private final Neo4jMethodNodeRepository neo4jMethodNodeRepository;
    private final EmbeddingService embeddingService;

    @GetMapping("/status")
    public ResponseEntity<ApiResponse<VectorGenerationTask>> getStatus(
            @RequestParam String projectPath) {
        projectPath = normalizePath(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
        VectorGenerationTask task = vectorGenerationService.getTaskStatus(projectPath);
        return ResponseEntity.ok(ApiResponse.success(task));
    }

    @PostMapping("/start")
    public ResponseEntity<ApiResponse<String>> startGeneration(
            @RequestParam String projectPath) {
        projectPath = normalizePath(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
        try {
            vectorGenerationService.startVectorGeneration(projectPath);
            return ResponseEntity.ok(ApiResponse.success("向量生成任务已启动"));
        } catch (Exception e) {
            return ResponseEntity.ok(ApiResponse.error(500, "向量生成服务不可用: " + e.getMessage()));
        }
    }

    @GetMapping("/status/batch")
    public ResponseEntity<ApiResponse<java.util.List<VectorGenerationTask>>> getStatusBatch(
            @RequestParam(required = false) String projectPaths) {
        java.util.List<VectorGenerationTask> tasks = new java.util.ArrayList<>();
        if (projectPaths == null || projectPaths.isBlank()) {
            return ResponseEntity.ok(ApiResponse.success(tasks));
        }
        String[] paths = projectPaths.split(",");

        for (String path : paths) {
            for (String scope : com.huawei.hisi.v8.V8Identity.resolveTokens(java.util.List.of(path.trim()))) {
                String normalizedPath = normalizePath(scope);
                if (!normalizedPath.isEmpty()) {
                    VectorGenerationTask task = vectorGenerationService.getTaskStatus(normalizedPath);
                    if (task != null) {
                        tasks.add(task);
                    }
                }
            }
        }

        return ResponseEntity.ok(ApiResponse.success(tasks));
    }

    /**
     * 查询缺失描述向量的方法数量及预览列表
     * GET /api/vector-generation/missing?projectPath=xxx&limit=50
     */
    @GetMapping("/missing")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> getMissing(
            @RequestParam String projectPath,
            @RequestParam(defaultValue = "50") int limit) {
        try {
            projectPath = normalizePath(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
            if (projectPath.isEmpty()) {
                return ResponseEntity.badRequest().body(ApiResponse.error("projectPath 不能为空"));
            }
            long totalMethods = neo4jMethodNodeRepository.countByProjectPath(projectPath);
            long missingCount = neo4jMethodNodeRepository.countMissingDescriptionEmbedding(projectPath);
            java.util.List<java.util.Map<String, Object>> rawPreview =
                    neo4jMethodNodeRepository.findMissingDescriptionEmbedding(projectPath, Math.min(limit, 100));
            // Spring Data Neo4j returns [{item: {nodeId, className, ...}}, ...] for map projections
            // Flatten to [{nodeId, className, ...}, ...]
            java.util.List<java.util.Map<String, Object>> preview = rawPreview.stream()
                    .map(row -> {
                        Object item = row.get("item");
                        if (item instanceof java.util.Map) {
                            @SuppressWarnings("unchecked")
                            java.util.Map<String, Object> map = (java.util.Map<String, Object>) item;
                            return map;
                        }
                        return row;
                    })
                    .toList();

            java.util.Map<String, Object> result = new java.util.HashMap<>();
            result.put("totalMethods", totalMethods);
            result.put("missingCount", missingCount);
            result.put("generatedCount", totalMethods - missingCount);
            result.put("preview", preview);

            return ResponseEntity.ok(ApiResponse.success(result));
        } catch (Exception e) {
            log.error("[VectorGeneration] /missing failed: projectPath={}, error={}", projectPath, e.getMessage(), e);
            return ResponseEntity.badRequest().body(ApiResponse.error("查询缺失向量失败: " + e.getMessage()));
        }
    }

    /**
     * 补齐缺失向量（仅处理 descriptionEmbedding 为 null 的方法）
     * POST /api/vector-generation/refresh-missing?projectPath=xxx
     * 等价于重新调用 startVectorGeneration，但语义更清晰：只补齐，不清空。
     */
    @PostMapping("/refresh-missing")
    public ResponseEntity<ApiResponse<String>> refreshMissing(
            @RequestParam String projectPath) {
        projectPath = normalizePath(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
        long missingCount = neo4jMethodNodeRepository.countMissingDescriptionEmbedding(projectPath);
        if (missingCount == 0) {
            return ResponseEntity.ok(ApiResponse.success("所有方法已有向量，无需补齐"));
        }
        try {
            vectorGenerationService.startVectorGeneration(projectPath);
            return ResponseEntity.ok(ApiResponse.success("补齐任务已启动，待处理 " + missingCount + " 个方法"));
        } catch (Exception e) {
            return ResponseEntity.ok(ApiResponse.error(500, "补齐任务启动失败: " + e.getMessage()));
        }
    }

    /**
     * 全量重新生成（先清除该项目所有描述和向量，再重新生成）
     * POST /api/vector-generation/regenerate?projectPath=xxx
     * 前端「项目管理 → 描述&向量 → 全量」仍在调用：4bc7915 的「0 调用死端点」审计漏判，勿再删。
     */
    @PostMapping("/regenerate")
    public ResponseEntity<ApiResponse<String>> regenerateAll(
            @RequestParam String projectPath) {
        projectPath = normalizePath(com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath));
        try {
            vectorGenerationService.regenerateAll(projectPath);
            return ResponseEntity.ok(ApiResponse.success("全量重新生成任务已启动"));
        } catch (Exception e) {
            return ResponseEntity.ok(ApiResponse.error(500, "全量重新生成失败: " + e.getMessage()));
        }
    }

    private String normalizePath(String path) {
        return com.huawei.hisi.utils.PathUtils.normalize(path);
    }
}
