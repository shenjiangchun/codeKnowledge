package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.knowledgegraph.util.KnowledgeGraphCommonUtils;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.KnowledgeGraphTask;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import com.huawei.hisi.v8.V8Identity;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 手动触发增量刷新（2026-12-30 统一触发入口）。
 *
 * <p>此前在 HTTP 线程里同步直调 {@code IncrementalKnowledgeGraphBuilder.incrementalRefresh}（全量解析 +
 * 同步 FULL 架构聚合），一个大仓请求能占住 Tomcat 线程几十分钟；用户反复点就是并发排队/报错。
 * 现统一改走 {@link KgGenerationQueue} 的增量入口（与全量构建共享严格串行队列、检查点校验、失败隔离、
 * 向量完成后由队列串行执行增量聚合），接口立即返回已入队任务，进度看 {@code GET /tasks/status}。</p>
 */
@RestController
@RequestMapping("/api/knowledge-graph")
@RequiredArgsConstructor
@Slf4j
public class RefreshController {

    private final KgGenerationQueue kgGenerationQueue;
    private final Neo4jGenerationCheckpointRepository checkpointRepository;

    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<Map<String, Object>>> refresh(@RequestBody RefreshRequest request) {
        if (request.projectPath() == null || request.projectPath().isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "projectPath is required"));
        }
        String scope;
        try {
            scope = com.huawei.hisi.v8.V8Identity.resolveSingleScope(request.projectPath());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, e.getMessage()));
        }
        String normalized = KnowledgeGraphCommonUtils.normalizePath(scope);
        if (checkpointRepository.findByProjectPath(normalized).isEmpty()) {
            log.warn("Refresh rejected — no checkpoint: {}", normalized);
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(ApiResponse.error(409, "No checkpoint found. Run full generation first: "
                            + normalized));
        }
        try {
            KnowledgeGraphTask task = kgGenerationQueue.enqueueIncremental(normalized);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("queued", true);
            out.put("task", task);
            return ResponseEntity.ok(ApiResponse.success(out));
        } catch (IllegalStateException e) {
            // 已在队列/正在执行/队列已满
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error(409, e.getMessage()));
        } catch (Exception e) {
            log.error("Refresh enqueue failed unexpectedly", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error(500, "Refresh failed: " + e.getMessage()));
        }
    }

    public record RefreshRequest(String projectPath, Boolean preview) {}
}
