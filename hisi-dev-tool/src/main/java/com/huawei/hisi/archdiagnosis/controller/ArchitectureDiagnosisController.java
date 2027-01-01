package com.huawei.hisi.archdiagnosis.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.domain.VerticalDomainNamer;
import com.huawei.hisi.archdiagnosis.model.ArchDiagnosisSnapshot;
import com.huawei.hisi.archdiagnosis.repository.ArchDiagnosisSnapshotRepository;
import com.huawei.hisi.archdiagnosis.service.ArchDiagnosisReportService;
import com.huawei.hisi.archdiagnosis.service.ArchReportMarkdownExporter;
import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.project.remote.model.RemoteProject;
import com.huawei.hisi.project.remote.service.RemoteProjectService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.huawei.hisi.v8.V8Identity;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 架构诊断独立核心能力：报告式诊断 + 可视看板。
 *
 * <p>所有端点均为只读 GET（受 {@code AdminOnlyInterceptor} 放行约束），同步一次返回。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/architecture-diagnosis")
@RequiredArgsConstructor
public class ArchitectureDiagnosisController {

    private final ArchDiagnosisReportService reportService;
    private final ArchDiagnosisSnapshotRepository snapshotRepository;
    private final ArchReportMarkdownExporter markdownExporter;
    private final VerticalDomainNamer verticalDomainNamer;
    private final ObjectMapper objectMapper;
    private final RemoteProjectService remoteProjectService;

    /**
     * 诊断口径与图谱一致：projectPath 在 Neo4j 里是 clone 全路径，而 {@code remote_project.local_path}
     * 存的是裸名——脚本/agent 直接拿裸名来查会整份报告查空。入口把裸名/相对路径扩成全路径。
     */
    private record RemotePathIndex(Map<String, String> fullByLocal, Set<String> fullPaths) {
    }

    private RemotePathIndex remotePathIndex() {
        Map<String, String> fullByLocal = new LinkedHashMap<>();
        Set<String> fullPaths = new HashSet<>();
        for (RemoteProject r : remoteProjectService.list()) {
            String full = r.getFullPath();
            if (full == null || full.isBlank()) {
                continue;
            }
            fullPaths.add(ProjectPathResolver.normalize(full));
            if (r.getLocalPath() != null && !r.getLocalPath().isBlank()) {
                fullByLocal.put(ProjectPathResolver.normalize(r.getLocalPath()), ProjectPathResolver.normalize(full));
            }
        }
        return new RemotePathIndex(fullByLocal, fullPaths);
    }

    private List<String> expandPaths(List<String> projectPaths) {
        RemotePathIndex idx = remotePathIndex();
        return com.huawei.hisi.v8.V8Identity.resolveTokens(
                ProjectPathResolver.expandToFullPaths(projectPaths, idx.fullByLocal(), idx.fullPaths()));
    }

    /** 单一报告端点：四层诊断报告（健康分 + 问题清单 + 各章数据）。persist=false 为实时查询，不落快照。 */
    @GetMapping("/report")
    public ApiResponse<Map<String, Object>> getReport(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) String language,
            @RequestParam(required = false, defaultValue = "true") boolean persist) {
        if (projectPaths == null || projectPaths.isEmpty()) {
            return ApiResponse.error(400, "projectPaths required");
        }
        try {
            // 「实时生成/刷新」：清空垂直领域命名缓存，重算命名（AI 深度分析/导出路径复用缓存）
            verticalDomainNamer.clearCache();
            return ApiResponse.success(reportService.generate(expandPaths(projectPaths), language, persist));
        } catch (Exception e) {
            log.error("[ArchDiagnosis] 报告生成失败", e);
            return ApiResponse.error(500, "Report generation failed: " + e.getMessage());
        }
    }

    /** 快照历史查询：单项目 scope 的健康总分 + 高/中/低趋势（不回传 reportJson）。 */
    @GetMapping("/snapshots")
    public ApiResponse<Map<String, Object>> getSnapshots(
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String projectPath,
            @RequestParam(defaultValue = "20") int limit) {
        // 2026-12-31 探索：scope/projectPath 都缺时 List.of(null) 先抛 NPE → HTTP 500，下面的 400 检查是死代码。
        // 先判空再构造 List。
        String rawScope = (scope != null && !scope.isBlank()) ? scope : projectPath;
        if (rawScope == null || rawScope.isBlank()) {
            return ApiResponse.error(400, "scope or projectPath required");
        }
        RemotePathIndex idx = remotePathIndex();
        List<String> expandedScopes = com.huawei.hisi.v8.V8Identity.resolveTokens(
                ProjectPathResolver.expandToFullPaths(List.of(rawScope), idx.fullByLocal(), idx.fullPaths()));
        if (expandedScopes.size() > 1) {
            return ApiResponse.error(400, "快照历史按单个仓库查询：多仓库项目请指定 repoId / projectPath");
        }
        String resolvedScope = expandedScopes.stream().findFirst().orElse("");
        if (resolvedScope == null || resolvedScope.isBlank()) {
            return ApiResponse.error(400, "scope or projectPath required");
        }
        List<ArchDiagnosisSnapshot> snapshots = snapshotRepository.listTrendByScope(resolvedScope, limit);
        List<Map<String, Object>> items = new ArrayList<>();
        for (ArchDiagnosisSnapshot s : snapshots) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", s.getId());
            item.put("scope", s.getScope());
            item.put("healthScore", s.getHealthScore());
            item.put("grade", s.getGrade());
            item.put("highCount", s.getHighCount());
            item.put("mediumCount", s.getMediumCount());
            item.put("lowCount", s.getLowCount());
            item.put("createdAt", s.getCreatedAt());
            items.add(item);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("snapshots", items);
        result.put("total", items.size());
        return ApiResponse.success(result);
    }

    /** 快照报告体：按 id 返回完整报告体 JSON（供前端「查看历史」与「进入页面展示最新快照」）。 */
    @GetMapping("/report/snapshot")
    public ApiResponse<Map<String, Object>> getSnapshotReport(@RequestParam Long snapshotId) {
        if (snapshotId == null) {
            return ApiResponse.error(400, "snapshotId required");
        }
        ArchDiagnosisSnapshot snapshot = snapshotRepository.findById(snapshotId);
        if (snapshot == null) {
            return ApiResponse.error(404, "Snapshot not found: " + snapshotId);
        }
        return ApiResponse.success(deserializeReport(snapshot.getReportJson()));
    }

    /**
     * 报告导出为 Markdown：
     * 支持 {@code projectPaths} 即时生成，或 {@code snapshotId} 从历史快照还原。
     */
    @GetMapping("/report/export")
    public ResponseEntity<?> exportReport(
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) Long snapshotId,
            @RequestParam(required = false) String language) {
        Map<String, Object> report;
        String filename;
        if (snapshotId != null) {
            ArchDiagnosisSnapshot snapshot = snapshotRepository.findById(snapshotId);
            if (snapshot == null) {
                return ResponseEntity.badRequest().body("Snapshot not found: " + snapshotId);
            }
            report = deserializeReport(snapshot.getReportJson());
            filename = "arch-diagnosis-snapshot-" + snapshotId + ".md";
        } else {
            if (projectPaths == null || projectPaths.isEmpty()) {
                return ResponseEntity.badRequest().body("projectPaths or snapshotId required");
            }
            report = reportService.generate(expandPaths(projectPaths), language, false);
            filename = "arch-diagnosis.md";
        }

        String markdown = markdownExporter.toMarkdown(report);
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
            .contentType(MediaType.parseMediaType("text/markdown; charset=UTF-8"))
            .body(markdown.getBytes(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deserializeReport(String json) {
        try {
            return objectMapper.readValue(json, Map.class);
        } catch (Exception e) {
            log.warn("[ArchDiagnosis] 反序列化快照报告体失败: {}", e.getMessage());
            return Map.of();
        }
    }
}