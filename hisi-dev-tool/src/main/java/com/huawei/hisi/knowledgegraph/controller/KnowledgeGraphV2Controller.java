package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.service.KnowledgeGraphQueries;
import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.neo4j.model.ServiceEntryGroup;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识图谱 V2 API —— 所有查询接口统一使用 projectPaths（必填），不再接受单个 projectPath。
 * 委托给 V1 控制器执行实际逻辑（projectPath 传 null）。
 */
@RestController
@RequestMapping("/api/v2/knowledge-graph")
@RequiredArgsConstructor
public class KnowledgeGraphV2Controller {

    private final KnowledgeGraphQueries v1;
    private final Neo4jEntryPointNodeRepository neo4jEntryPointNodeRepository;
    private final Neo4jApiClientNodeRepository neo4jApiClientNodeRepository;
    private final GenerationController generationController;

    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> getStatus(
            @RequestParam List<String> projectPaths) {
        return v1.getStatus(null, projectPaths);
    }

    @GetMapping("/status/batch")
    public ApiResponse<List<Map<String, Object>>> getBatchStatus(
            @RequestParam List<String> projectPaths) {
        return v1.getBatchStatus(projectPaths);
    }

    @GetMapping("/classes")
    public ApiResponse<Map<String, Object>> getClasses(
            @RequestParam List<String> projectPaths,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(required = false) String keyword) {
        return v1.getClasses(null, projectPaths, page, pageSize, keyword);
    }

    @GetMapping("/git-status")
    public ResponseEntity<Map<String, Object>> getGitStatus(
            @RequestParam List<String> projectPaths) {
        return v1.getGitStatus(null, projectPaths);
    }

    /**
     * 根入口：{@code crossService} 默认开启，别的微服务隔着机机接口调进来的入口也算，带 serviceName / crossService。
     * 多仓契约：nodeId 精确指定方法；或 projectPath 收窄仓库；同名方法跨多仓且未消歧返回 400。
     */
    @GetMapping("/root-entries")
    public ApiResponse<Map<String, Object>> getRootEntries(
            @RequestParam(required = false) String className,
            @RequestParam(required = false) String methodName,
            @RequestParam(required = false) String nodeId,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getRootEntries(className, methodName, projectPath, projectPaths, nodeId, crossService);
    }

    @GetMapping("/callees-tree")
    public ApiResponse<CallChainGraphResponse> getCalleesTree(
            @RequestParam(required = false) String className,
            @RequestParam(required = false) String methodName,
            @RequestParam(required = false) String nodeId,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "10") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getCalleesTree(className, methodName, projectPath, projectPaths, maxDepth, crossService, nodeId);
    }

    @GetMapping("/entry-types")
    public ApiResponse<List<String>> getDistinctEntryTypes(
            @RequestParam List<String> projectPaths) {
        return v1.getDistinctEntryTypes(null, projectPaths);
    }

    @GetMapping("/entry-points")
    public ApiResponse<Map<String, Object>> getEntryPoints(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) String entryType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String keyword) {
        return v1.getEntryPoints(null, projectPaths, entryType, page, pageSize, keyword);
    }

    /**
     * @param crossService 是否沿跨服务弱依赖边（CALLS_REMOTE）展开，默认开启；传 false 只看项目内调用
     */
    @GetMapping("/call-chain/by-key")
    public ApiResponse<Map<String, Object>> getCallChainByKey(
            @RequestParam String entryKey,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getCallChainByKey(entryKey, projectPath, projectPaths, crossService);
    }

    @GetMapping("/call-chain/graph")
    public ApiResponse<CallChainGraphResponse> getCallChainGraph(
            @RequestParam String entryKey,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "true") boolean includeCycles,
            @RequestParam(defaultValue = "50") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getCallChainGraph(entryKey, projectPath, projectPaths, includeCycles, maxDepth, crossService);
    }

    /** 向上调用链：从某方法往上追溯到入口；跨服务时别的微服务调进来的调用方也会带出来。 */
    @GetMapping("/call-chain/upstream")
    public ApiResponse<CallChainGraphResponse> getUpstreamCallChain(
            @RequestParam String nodeId,
            @RequestParam List<String> projectPaths,
            @RequestParam(defaultValue = "10") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getUpstreamCallChain(nodeId, null, projectPaths, maxDepth, crossService);
    }

    @GetMapping("/call-chain/downstream")
    public ApiResponse<CallChainGraphResponse> getDownstreamCallChain(
            @RequestParam String nodeId,
            @RequestParam List<String> projectPaths,
            @RequestParam(defaultValue = "10") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getDownstreamCallChain(nodeId, null, projectPaths, maxDepth, crossService);
    }

    /** 哪些入口会调用指定方法；跨服务时别的微服务的入口也算受影响。支持 nodeId / projectPath 多仓消歧。 */
    @GetMapping("/call-chain/affecting")
    public ApiResponse<List<Map<String, Object>>> getCallChainsAffecting(
            @RequestParam(required = false) String className,
            @RequestParam(required = false) String methodName,
            @RequestParam(required = false) String nodeId,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getCallChainsAffecting(className, methodName, projectPath, projectPaths, crossService, nodeId);
    }

    /**
     * 爆炸半径。nodeId 含路径分隔符（项目路径在前缀里），放路径变量里要么没法编码要么被路由截断，所以用查询参数。
     */
    @GetMapping("/blast-radius")
    public ApiResponse<Map<String, Object>> getBlastRadiusByQuery(
            @RequestParam String nodeId,
            @RequestParam List<String> projectPaths,
            @RequestParam(defaultValue = "5") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return v1.getBlastRadius(nodeId, maxDepth, null, projectPaths, crossService);
    }

    /** 服务拓扑：有跨服务弱依赖边时是微服务粒度（:Service + CALLS_REMOTE），否则退回按类名聚合。 */
    @GetMapping("/service-topology")
    public ApiResponse<Map<String, Object>> getServiceTopology(@RequestParam List<String> projectPaths) {
        return v1.getServiceTopology(null, projectPaths, null);
    }

    @GetMapping("/method/search")
    public ApiResponse<List<Map<String, Object>>> searchMethods(
            @RequestParam String keyword,
            @RequestParam List<String> projectPaths,
            @RequestParam(defaultValue = "50") int limit) {
        return v1.searchMethods(keyword, null, projectPaths, limit);
    }

    @GetMapping("/method/detail")
    public ApiResponse<Map<String, Object>> getMethodDetail(
            @RequestParam String nodeId,
            @RequestParam List<String> projectPaths) {
        return v1.getMethodDetail(nodeId, null, projectPaths);
    }

    @GetMapping("/method/by-class")
    public ApiResponse<List<Map<String, Object>>> getMethodsByClass(
            @RequestParam String className,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        return v1.getMethodsByClass(className, projectPath, projectPaths);
    }

    @GetMapping("/bridge-stats")
    public ApiResponse<BridgeStats> getBridgeStats(
            @RequestParam List<String> projectPaths) {
        return v1.getBridgeStats(null, projectPaths);
    }

    @GetMapping("/bridges/by-type")
    public ApiResponse<List<Map<String, Object>>> getBridgesByType(
            @RequestParam String bridgeType,
            @RequestParam List<String> projectPaths) {
        return v1.getBridgesByType(bridgeType, null, projectPaths);
    }

    @GetMapping("/projects")
    public ApiResponse<List<String>> getProjects() {
        return v1.getProjects();
    }

    /**
     * 按真实微服务名聚合查询入口点（支持分页与可选类型/关键字过滤）
     */
    @GetMapping("/entry-points/grouped")
    public ApiResponse<Map<String, Object>> getEntryPointsGrouped(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) String entryType,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        projectPaths = com.huawei.hisi.knowledgegraph.util.ProjectPathResolver.resolve(null, projectPaths);
        String resolvedType = KnowledgeGraphController.normalizeEntryType(entryType);
        String trimmedKeyword = keyword != null && !keyword.isBlank() ? keyword.trim() : null;
        long skip = (long) (page - 1) * pageSize;
        List<ServiceEntryGroup> groups = neo4jEntryPointNodeRepository
                .findByProjectPathsGroupedByServiceNamePaged(projectPaths, resolvedType, trimmedKeyword, skip, pageSize);
        long total = neo4jEntryPointNodeRepository
                .countServiceNamesByProjectPaths(projectPaths, resolvedType, trimmedKeyword);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", groups);
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        return ApiResponse.success(result);
    }

    // ==================== 聚合视图端点（multi-perspective-platform Phase 2） ====================

    @GetMapping("/dashboard")
    public ApiResponse<Map<String, Object>> getDashboard(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) String language) {
        return v1.getDashboard(null, projectPaths, language);
    }

    @GetMapping("/dsm")
    public ApiResponse<Map<String, Object>> getDsm(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) String language,
            @RequestParam(required = false, defaultValue = "package") String level) {
        return v1.getDsm(null, projectPaths, language, level);
    }

    @GetMapping("/dsm/drill-down")
    public ApiResponse<Map<String, Object>> getDsmDrillDown(
            @RequestParam List<String> projectPaths,
            @RequestParam List<String> modules) {
        return v1.getDsmDrillDown(null, projectPaths, modules);
    }

    @PostMapping("/architecture-analysis")
    public ApiResponse<Map<String, Object>> runArchitectureAnalysis(
            @RequestParam List<String> projectPaths) {
        return v1.runArchitectureAnalysis(null, projectPaths);
    }

    @GetMapping("/architecture-analysis/status")
    public ApiResponse<List<GenerationTask>> getArchitectureAnalysisStatus(
            @RequestParam List<String> projectPaths) {
        return v1.getArchitectureAnalysisStatus(null, projectPaths);
    }

    @GetMapping("/package-cycles")
    public ApiResponse<Map<String, Object>> getPackageCycles(
            @RequestParam List<String> projectPaths) {
        return v1.getPackageCycles(null, projectPaths);
    }

    @GetMapping("/package-dependencies")
    public ApiResponse<Map<String, Object>> getPackageDependencies(
            @RequestParam List<String> projectPaths) {
        return v1.getPackageDependencies(null, projectPaths);
    }

    @GetMapping("/class-layer-violations")
    public ApiResponse<Map<String, Object>> getClassLayerViolations(
            @RequestParam List<String> projectPaths) {
        return v1.getClassLayerViolations(null, projectPaths);
    }

    @GetMapping("/layer-domain-matrix")
    public ApiResponse<Map<String, Object>> getLayerDomainMatrix(
            @RequestParam List<String> projectPaths) {
        return v1.getLayerDomainMatrix(null, projectPaths);
    }

    @GetMapping("/class-ego-net")
    public ApiResponse<Map<String, Object>> getClassEgoNet(
            @RequestParam List<String> projectPaths,
            @RequestParam(required = false) List<String> packages) {
        return v1.getClassEgoNet(null, projectPaths, packages);
    }

    @PostMapping("/test-suggestions")
    public ApiResponse<Map<String, Object>> generateTestSuggestions(
            @RequestParam String nodeId,
            @RequestParam List<String> projectPaths) {
        return generationController.generateTestSuggestions(nodeId, null, projectPaths);
    }

    @PostMapping("/refactor-suggestions")
    public ApiResponse<Map<String, Object>> generateRefactorSuggestions(
            @RequestParam String moduleName,
            @RequestParam List<String> projectPaths) {
        return generationController.generateRefactorSuggestions(moduleName, null, projectPaths);
    }

    /**
     * 查某后端接口（EntryPoint）的前端调用方列表（沿 CALLS_BACKEND 边反向，带置信度）。
     * 供 MCP 工具 kg_api_consumers 直接调用。
     */
    @GetMapping("/api-consumers")
    public ApiResponse<Map<String, Object>> getApiConsumers(@RequestParam String entryId) {
        List<com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository.ApiConsumerRow> consumers =
                neo4jApiClientNodeRepository.findApiConsumersByEntryId(entryId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("entryId", entryId);
        result.put("consumers", consumers);
        return ApiResponse.success(result);
    }

    /**
     * 查某前端 ApiClient 调用的后端接口列表（沿 CALLS_BACKEND 边正向，带置信度）。
     * 供 MCP 工具 kg_backend_deps 直接调用。
     */
    @GetMapping("/backend-deps")
    public ApiResponse<Map<String, Object>> getBackendDeps(@RequestParam String apiClientId) {
        List<com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository.BackendDepRow> deps =
                neo4jApiClientNodeRepository.findBackendDepsByApiClientId(apiClientId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("apiClientId", apiClientId);
        result.put("deps", deps);
        return ApiResponse.success(result);
    }
}
