package com.huawei.hisi.knowledgegraph.controller;

import com.huawei.hisi.knowledgegraph.service.KnowledgeGraphQueries;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.utils.PathUtils;
import jakarta.servlet.http.HttpServletRequest;
import java.io.File;
import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.knowledgegraph.aggregation.stage.LayeredRuleEngine;
import com.huawei.hisi.knowledgegraph.aggregation.stage.BuildModuleGraphAssembler;
import com.huawei.hisi.knowledgegraph.aggregation.stage.ModuleLayerRuleEngine;
import com.huawei.hisi.knowledgegraph.aggregation.stage.TarjanSccDetector;
import com.huawei.hisi.knowledgegraph.aggregation.stage.CycleClassifier;
import com.huawei.hisi.knowledgegraph.aggregation.stage.ClassLayerViolationDetector;
import com.huawei.hisi.knowledgegraph.aggregation.stage.ClassLayerRoleDetector;
import com.huawei.hisi.knowledgegraph.model.BridgeRelation;
import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.knowledgegraph.model.CallCycleInfo;
import com.huawei.hisi.knowledgegraph.model.EntryPointType;
import com.huawei.hisi.knowledgegraph.model.GitStatus;
import com.huawei.hisi.knowledgegraph.model.GraphEdge;
import com.huawei.hisi.knowledgegraph.model.GraphNode;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.knowledgegraph.scanner.MyBatisXmlScanner;
import com.huawei.hisi.knowledgegraph.service.GitStatusService;
import com.huawei.hisi.knowledgegraph.service.ArchitectureAnalysisService;
import com.huawei.hisi.knowledgegraph.service.DtoSchemaResolver;
import com.huawei.hisi.knowledgegraph.service.KgGenerationQueue;
import com.huawei.hisi.knowledgegraph.service.KnowledgeGraphBuilder;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.KnowledgeGraphTask;
import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.EntryPointNode;
import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.SqlNode;
import com.huawei.hisi.neo4j.model.ModuleNode;
import com.huawei.hisi.neo4j.model.ClassNode;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jEntryPointNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jSqlNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jDataModelNodeRepository;
import com.huawei.hisi.neo4j.repository.ModuleNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jClassNodeRepository;
import com.huawei.hisi.service.KnowledgeGraphTaskService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.Session;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/**
 * 知识图谱 API 控制器
 * 增强版：支持调用链查询、深度信息、接口实现追踪、任务状态管理
 *
 * 数据存储：使用 Neo4j 作为主存储（包括 SQL 节点）
 */
@RestController
@RequestMapping("/api/knowledge-graph")
@Slf4j
@RequiredArgsConstructor
public class KnowledgeGraphController implements KnowledgeGraphQueries {

    /**
     * 调用链图展开预算：共享工具方法（String/Optional/日志等）扇出极大，深度一深节点数指数爆炸，
     * 一次查询能跑十几分钟还连带拖垮同库的其它接口（2026-12-16 角色复测：callees-tree 挂死 15 分钟）。
     * 达到预算就停，响应带 truncated=true，前端提示把深度调小或换个起点。
     */
    private static final int CHAIN_GRAPH_MAX_NODES = 600;
    private static final int CHAIN_GRAPH_MAX_EDGES = 1500;

    /**
     * 2026-12-30 PERF-1：/status 的可达方法数按路径缓存 60 秒——BFS 已把环图上的指数路径枚举
     * 降为线性，但前端轮询/多标签页仍会重复触发；建图/刷新后最长 60s 自动失效（不引入失效回调）。
     */
    private static final long CALL_CHAIN_CACHE_TTL_MS = 60_000L;
    private final Map<String, Object[]> callChainCountCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 遍历预算：节点/边达到上限即截断（truncated=true），保证查询有界。 */
    private static final class ChainBudget {
        boolean truncated;
    }

    private final KnowledgeGraphBuilder knowledgeGraphBuilder;
    private final KnowledgeGraphTaskService taskService;
    private final KgGenerationQueue kgGenerationQueue;

    // Neo4j Driver (for raw Cypher queries)
    private final Driver neo4jDriver;
    private final SessionConfig neo4jSessionConfig;

    // Neo4j Repository (主数据源)
    private final Neo4jMethodNodeRepository neo4jMethodNodeRepository;
    private final Neo4jEntryPointNodeRepository neo4jEntryPointNodeRepository;
    private final Neo4jApiClientNodeRepository neo4jApiClientNodeRepository;
    private final Neo4jComponentNodeRepository neo4jComponentNodeRepository;
    private final Neo4jSqlNodeRepository neo4jSqlNodeRepository;
    private final Neo4jDataModelNodeRepository neo4jDataModelNodeRepository;

    private final GitStatusService gitStatusService;
    private final GenerationTaskRepository generationTaskRepository;

    // MyBatis Scanner
    private final MyBatisXmlScanner myBatisXmlScanner;

    // DTO schema resolver (parameter form schema for APM debug)
    private final DtoSchemaResolver dtoSchemaResolver;

    private final LayeredRuleEngine layeredRuleEngine;

    // 构建模块级依赖分析（查询时内存拼边 + 分层规则）
    private final ModuleNodeRepository moduleNodeRepository;
    private final BuildModuleGraphAssembler buildModuleGraphAssembler;
    private final ModuleLayerRuleEngine moduleLayerRuleEngine;

    // 包级 + 类级双粒度架构分析
    private final TarjanSccDetector tarjanSccDetector;
    private final CycleClassifier cycleClassifier;
    private final ClassLayerViolationDetector classLayerViolationDetector;
    private final Neo4jClassNodeRepository neo4jClassNodeRepository;
    private final ArchitectureAnalysisService architectureAnalysisService;
    /** 跨层事实读取：CALLS_BACKEND 相连的项目（搜索范围展开用） */
    private final com.huawei.hisi.knowledgegraph.link.FrontendBackendFactReader frontendBackendFactReader;
    /** 跨服务事实读取：服务身份、CALLS_REMOTE 出入边（调用链带出跨服务关系时用） */
    private final com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader crossServiceFactReader;

    // ============================================================
    // 任务管理接口（异步生成）
    // ============================================================

    /**
     * 启动知识图谱生成任务（异步）
     * POST /api/knowledge-graph/tasks/generate?projectPath=xxx
     */
    @PostMapping("/tasks/generate")
    public ResponseEntity<?> startTask(
            @RequestParam String projectPath,
            @RequestParam(required = false) String excludePaths,
            @RequestParam(required = false, defaultValue = "true") boolean generateVector,
            @RequestParam(required = false, defaultValue = "true") boolean generateArchitecture,
            @RequestParam(required = false, defaultValue = "reuse") String buildMode) {
        try {
            projectPath = ProjectPathResolver.resolveSingle(projectPath, null);
        } catch (IllegalArgumentException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "INVALID_PROJECT");
            error.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(error);
        }
        projectPath = normalizePath(projectPath);
        List<String> excludeList = null;
        if (excludePaths != null && !excludePaths.isBlank()) {
            excludeList = Arrays.stream(excludePaths.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(Collectors.toList());
        }
        try {
            KnowledgeGraphTask task = taskService.startTask(projectPath, excludeList, generateVector,
                    generateArchitecture, com.huawei.hisi.knowledgegraph.service.BuildMode.fromString(buildMode));
            return ResponseEntity.ok(task);
        } catch (IllegalArgumentException e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "INVALID_PROJECT");
            error.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(error);
        } catch (IllegalStateException e) {
            Map<String, Object> error = new HashMap<>();
            String message = e.getMessage();

            // 区分 Git 校验失败和任务正在运行
            if (message != null && (message.contains("未提交") || message.contains("未推送") || message.contains("Git 状态检查失败"))) {
                error.put("error", "GIT_CHECK_FAILED");
                error.put("message", message);
                return ResponseEntity.status(400).body(error);
            } else {
                error.put("error", "TASK_RUNNING");
                error.put("message", message);
                KnowledgeGraphTask existingTask = taskService.getLatestTask(projectPath);
                if (existingTask != null) {
                    error.put("runningTask", existingTask);
                }
                return ResponseEntity.status(409).body(error);
            }
        }
    }

    /**
     * 批量查询任务状态
     * GET /api/knowledge-graph/tasks/status?projectPaths=D:/path1,D:/path2
     */
    @GetMapping("/tasks/status")
    public ResponseEntity<List<KnowledgeGraphTask>> getTaskStatus(
            @RequestParam(required = false) String projectPaths) {

        List<String> pathList = null;
        if (projectPaths != null && !projectPaths.trim().isEmpty()) {
            pathList = ProjectPathResolver.resolve(null, Arrays.asList(projectPaths.split(",")));
        }

        List<KnowledgeGraphTask> tasks = taskService.getTaskStatus(pathList);
        return ResponseEntity.ok(tasks);
    }

    /**
     * 取消排队中的知识图谱生成任务。
     * POST /api/knowledge-graph/tasks/cancel?projectPath=xxx
     * 只能取消还在队列里等待的（PENDING）；正在构建的那个不动——中途杀构建/向量进程会留下半截图谱，
     * 需要单独设计，不在本端点范围。取消后任务标 FAILED，可重新触发。
     */
    @PostMapping("/tasks/cancel")
    public ResponseEntity<?> cancelQueuedTask(@RequestParam String projectPath) {
        try {
            projectPath = ProjectPathResolver.resolveSingle(projectPath, null);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(ApiResponse.error(400, e.getMessage()));
        }
        boolean cancelled = kgGenerationQueue.cancelQueued(projectPath);
        if (!cancelled) {
            return ResponseEntity.ok(ApiResponse.error(409, "该任务不在排队中（可能正在构建或已结束），无法取消"));
        }
        return ResponseEntity.ok(ApiResponse.success("已取消排队"));
    }

    /**
     * 批量启动知识图谱生成任务（排队执行）
     * POST /api/knowledge-graph/tasks/generate-batch
     * 多个项目依次入队，完整完成一个（图谱+描述+向量）后再做下一个。
     */
    @PostMapping("/tasks/generate-batch")
    public ResponseEntity<?> startTaskBatch(
            @RequestBody Map<String, Object> request) {
        @SuppressWarnings("unchecked")
        List<String> projectPaths = (List<String>) request.get("projectPaths");
        @SuppressWarnings("unchecked")
        List<String> excludePaths = (List<String>) request.get("excludePaths");
        String buildMode = request.get("buildMode") != null
                ? request.get("buildMode").toString()
                : "reuse";
        boolean generateVector = !(request.get("generateVector") instanceof Boolean b) || b;
        boolean generateArchitecture = !(request.get("generateArchitecture") instanceof Boolean b) || b;

        if (projectPaths == null || projectPaths.isEmpty()) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "INVALID_REQUEST");
            error.put("message", "projectPaths 不能为空");
            return ResponseEntity.badRequest().body(error);
        }

        // 规范化路径
        projectPaths = ProjectPathResolver.resolve(null, projectPaths).stream()
                .map(this::normalizePath)
                .filter(p -> !p.isEmpty())
                .distinct()
                .collect(Collectors.toList());

        try {
            List<KnowledgeGraphTask> tasks = kgGenerationQueue.enqueueBatch(projectPaths, excludePaths,
                    generateVector, generateArchitecture,
                    com.huawei.hisi.knowledgegraph.service.BuildMode.fromString(buildMode));
            return ResponseEntity.ok(tasks);
        } catch (Exception e) {
            Map<String, Object> error = new HashMap<>();
            error.put("error", "BATCH_ENQUEUE_FAILED");
            error.put("message", e.getMessage());
            return ResponseEntity.internalServerError().body(error);
        }
    }

    // ============================================================
    // 项目与类查询接口（替代旧 callchain 接口）
    // ============================================================

    /**
     * 获取所有已生成知识图谱的项目路径列表
     * GET /api/knowledge-graph/projects
     * 替代旧的 /api/callchain/projects 接口
     */
    @GetMapping("/projects")
    public ApiResponse<List<String>> getProjects() {
        List<String> projects = neo4jMethodNodeRepository.findDistinctProjectPaths();
        return ApiResponse.success(projects);
    }

    /**
     * 获取项目下的所有类名列表
     * GET /api/knowledge-graph/classes?projectPath=xxx
     * 替代旧的 /api/callchain/classes 接口
     */
    @GetMapping("/classes")
    public ApiResponse<Map<String, Object>> getClasses(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "50") int pageSize,
            @RequestParam(required = false) String keyword) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        long skip = (long) (page - 1) * pageSize;
        List<String> classes;
        long total;

        if (keyword != null && !keyword.isBlank()) {
            classes = neo4jMethodNodeRepository.findDistinctClassNamesByProjectPathsAndKeywordPaged(paths, keyword, skip, pageSize);
            total = neo4jMethodNodeRepository.countDistinctClassNamesByProjectPathsAndKeyword(paths, keyword);
        } else {
            classes = neo4jMethodNodeRepository.findDistinctClassNamesByProjectPathsPaged(paths, skip, pageSize);
            total = neo4jMethodNodeRepository.countDistinctClassNamesByProjectPaths(paths);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", classes);
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        return ApiResponse.success(result);
    }

    // ============================================================
    // Git 状态与增量更新接口
    // ============================================================

    /**
     * 获取项目 Git 状态
     * GET /api/knowledge-graph/git-status?projectPath=xxx
     *
     * @param projectPath 项目路径
     * @return Git 状态信息
     */
    @GetMapping("/git-status")
    public ResponseEntity<Map<String, Object>> getGitStatus(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "projectPath or projectPaths required"));
        }
        String resolvedPath = paths.get(0);
        Map<String, Object> result = new HashMap<>();

        try {
            // 获取 Git 状态
            GitStatus gitStatus = gitStatusService.getGitStatus(resolvedPath);
            result.put("isClean", gitStatus.isClean());
            result.put("commitHash", gitStatus.getCommitHash());
            result.put("branch", gitStatus.getBranch());
            result.put("hasUncommittedChanges", gitStatus.isHasUncommittedChanges());
            result.put("hasUnpushedCommits", gitStatus.isHasUnpushedCommits());
            result.put("unpushedCommitCount", gitStatus.getUnpushedCommitCount());
            if (gitStatus.getCheckError() != null) {
                result.put("checkError", gitStatus.getCheckError());
            }

            // 检查是否有历史记录
            boolean hasHistory = gitStatus.getCommitHash() != null;
            result.put("hasHistory", hasHistory);

            // 获取上次生成的 commit hash (stored in errorMessage field of KG_LOG tasks)
            String lastGeneratedCommit = null;
            Optional<GenerationTask> lastLog = generationTaskRepository.findLatestByProjectPathAndType(resolvedPath, "KG_LOG");
            if (lastLog.isPresent()) {
                lastGeneratedCommit = lastLog.get().getErrorMessage();
            }
            result.put("lastGeneratedCommit", lastGeneratedCommit);

            return ResponseEntity.ok(result);
        } catch (Exception e) {
            log.error("获取 Git 状态失败: {}", resolvedPath, e);
            result.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(result);
        }
    }

    /**
     * 执行增量生成（统一入口，2026-12-30 治理）
     * POST /api/knowledge-graph/incremental
     *
     * <p>此前走 V1 旧实现（IncrementalUpdateService：逐文件 new JavaParser 全量重扫、无锁、逐条同步调 LLM），
     * 与队列/同步刷新并行存在、可同时触发；现已下线，统一改走 KG 队列的增量入口——与全量构建共享
     * 严格串行队列、检查点校验、失败隔离（与 /tasks/generate?buildMode=incremental 同一条链路）。</p>
     *
     * @param request 请求体，包含 projectPath
     * @return 入队结果（task 为 PENDING 任务，前端轮询 /tasks/status 看进度）
     */
    @PostMapping("/incremental")
    public ResponseEntity<Map<String, Object>> incrementalGenerate(@RequestBody Map<String, String> request) {
        String projectPath = request.get("projectPath");
        Map<String, Object> result = new HashMap<>();

        if (projectPath == null || projectPath.isEmpty()) {
            result.put("success", false);
            result.put("error", "项目路径不能为空");
            return ResponseEntity.badRequest().body(result);
        }

        try {
            projectPath = ProjectPathResolver.resolveSingle(projectPath, null);
            KnowledgeGraphTask task = kgGenerationQueue.enqueueIncremental(projectPath);
            result.put("success", true);
            result.put("task", task);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            log.warn("增量生成参数错误: {}", e.getMessage());
            result.put("success", false);
            result.put("error", e.getMessage());
            return ResponseEntity.badRequest().body(result);
        } catch (IllegalStateException e) {
            log.warn("增量生成状态错误: {}", e.getMessage());
            result.put("success", false);
            result.put("error", e.getMessage());
            return ResponseEntity.status(409).body(result);
        } catch (Exception e) {
            log.error("增量生成入队失败: {}", projectPath, e);
            result.put("success", false);
            result.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(result);
        }
    }

    // ============================================================
    // 同步生成接口已删除（原 POST /generate 与异步队列抢 generationSemaphore，
    // 且前端无调用方）。生成统一走 /tasks/generate 异步队列。
    // ============================================================

    /** PERF-1：可达方法数按路径集合缓存 60s；未命中时走有界 BFS（CallChainReachability）。 */
    private long cachedCallChainCount(List<String> paths) {
        String key = String.join("|", new TreeSet<>(paths));
        long now = System.currentTimeMillis();
        Object[] hit = callChainCountCache.get(key);
        if (hit != null && now - (Long) hit[1] < CALL_CHAIN_CACHE_TTL_MS) {
            return (Long) hit[0];
        }
        long count;
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            count = com.huawei.hisi.knowledgegraph.service.CallChainReachability
                    .countReachableMethods(session, paths, 50);
        }
        if (callChainCountCache.size() > 64) {
            callChainCountCache.clear();
        }
        callChainCountCache.put(key, new Object[]{count, now});
        return count;
    }

    /**
     * 获取知识图谱状态（包含任务状态）
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> getStatus(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error("projectPath or projectPaths is required");
        }
        log.info("[KG Status] Query for paths={}", paths);

        // 获取数据统计 - 使用 Neo4j（IN 批量查询）
        int methodNodeCount = (int) neo4jMethodNodeRepository.countByProjectPaths(paths);
        int callRelationCount = (int) neo4jMethodNodeRepository.countCallRelationsByProjectPaths(paths);
        int entryPointCount = (int) neo4jEntryPointNodeRepository.countByProjectPaths(paths);
        log.info("[KG Status] Neo4j IN-match counts: methods={}, relations={}, entryPoints={}",
            methodNodeCount, callRelationCount, entryPointCount);

        // 如果 Neo4j 数据为空，列出数据库中的 projectPath
        if (methodNodeCount == 0 && entryPointCount == 0) {
            try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
                var pathsResult = session.run(
                    "MATCH (n) WHERE n.projectPath IS NOT NULL RETURN DISTINCT n.projectPath as path, labels(n) as labels LIMIT 5"
                );
                log.info("[KG Status] Neo4j has data with projectPath:");
                while (pathsResult.hasNext()) {
                    var rec = pathsResult.next();
                    log.info("[KG Status]   path='{}', labels={}", rec.get("path").asString(""), rec.get("labels").asList(v -> v.asString()));
                }
            }
        }

        // Neo4j 数据：接口实现数量（IN 查询）
        int interfaceImplCount;
        try (Session neoSession = neo4jDriver.session(neo4jSessionConfig)) {
            interfaceImplCount = neoSession.run(
                "MATCH (c)-[:IMPLEMENTS]->(i) WHERE c.projectPath IN $paths RETURN count(c) AS cnt",
                Map.of("paths", paths)
            ).single().get("cnt").asInt();
        }
        // 使用 Neo4j 计算调用链覆盖的方法数量（PERF-1：有界 BFS + 60s 缓存，替代 CALLS*0..50 全路径枚举）
        long callChainCount = cachedCallChainCount(paths);
        // 使用 Neo4j 统计入口点数量
        long entryCount = neo4jEntryPointNodeRepository.countByProjectPaths(paths);
        log.info("[KG Status] Neo4j counts: interfaceImpls={}", interfaceImplCount);
        log.info("[KG Status] Neo4j callChain coverage: reachableMethods={}, entryPoints={}",
            callChainCount, entryCount);

        // 获取任务状态（取第一个路径的最新任务）
        String primaryPath = paths.get(0);
        KnowledgeGraphTask latestTask = taskService.getLatestTask(primaryPath);

        // 判断生成状态
        String status = "not_generated";
        if (latestTask != null) {
            status = latestTask.getStatus().toLowerCase(); // PENDING, RUNNING, COMPLETED, FAILED -> lowercase
        } else if (methodNodeCount > 0 || callRelationCount > 0 || entryPointCount > 0) {
            status = "generated";
        }

        Map<String, Object> result = new HashMap<>();
        result.put("projectPath", primaryPath);
        result.put("status", status);
        result.put("methodNodeCount", methodNodeCount);
        result.put("callRelationCount", callRelationCount);
        result.put("entryPointCount", entryPointCount);
        result.put("interfaceImplCount", interfaceImplCount);
        result.put("callChainCount", callChainCount);
        result.put("entryCount", entryCount);

        // DataModel 统计
        try {
            long dataModelCount = paths.stream()
                .mapToLong(neo4jDataModelNodeRepository::countByProjectPath).sum();
            long usesModelCount = paths.stream()
                .mapToLong(p -> neo4jDataModelNodeRepository.countUsesModelRelations(p)).sum();
            result.put("dataModelCount", dataModelCount);
            result.put("usesModelRelationCount", usesModelCount);
        } catch (Exception e) {
            log.debug("[KG Status] DataModel count failed: {}", e.getMessage());
            result.put("dataModelCount", 0);
            result.put("usesModelRelationCount", 0);
        }

        // 添加任务信息
        if (latestTask != null) {
            result.put("taskId", latestTask.getId());
            result.put("taskStatus", latestTask.getStatus());
            result.put("startTime", latestTask.getStartTime());
            result.put("endTime", latestTask.getEndTime());
            result.put("costTimeMs", latestTask.getCostTimeMs());
            result.put("errorMessage", latestTask.getErrorMessage());
        }

        return ApiResponse.success(result);
    }

    /**
     * 批量查询多个项目的知识图谱状态
     * GET /api/knowledge-graph/status/batch?projectPaths=D:/path1&projectPaths=D:/path2
     *
     * 返回 List 形式，便于前端按数组迭代；每个元素自带 projectPath 字段。
     * projectPaths 为空或缺失时返回空列表（避免 MissingServletRequestParameterException）。
     */
    @GetMapping("/status/batch")
    public ApiResponse<List<Map<String, Object>>> getBatchStatus(
            @RequestParam(required = false) List<String> projectPaths) {
        List<Map<String, Object>> batchResult = new ArrayList<>();
        if (projectPaths == null || projectPaths.isEmpty()) {
            log.info("[KG Batch Status] projectPaths empty, returning empty list");
            return ApiResponse.success(batchResult);
        }

        // 规范化路径（去空、去重）
        List<String> paths = ProjectPathResolver.resolve(null, projectPaths).stream()
                .filter(p -> p != null && !p.isBlank())
                .map(ProjectPathResolver::normalize)
                .distinct()
                .collect(Collectors.toList());
        if (paths.isEmpty()) {
            return ApiResponse.success(batchResult);
        }

        // 每指标一次 IN + GROUP BY 查询（3 次 Neo4j 往返，替代原循环 N×8 次）
        Map<String, Long> methodCounts = new HashMap<>();
        Map<String, Long> relationCounts = new HashMap<>();
        Map<String, Long> entryCounts = new HashMap<>();
        boolean countQueryFailed = false;
        try {
            methodCounts.putAll(groupedCountByProjectPath(
                "MATCH (m:Method) WHERE m.projectPath IN $projectPaths RETURN m.projectPath AS projectPath, count(m) AS cnt",
                paths));
        } catch (Exception e) {
            countQueryFailed = true;
            log.warn("[KG Batch Status] grouped method count failed: {}", e.getMessage());
        }
        try {
            relationCounts.putAll(groupedCountByProjectPath(
                "MATCH (caller:Method)-[r:CALLS]->(callee:Method) WHERE caller.projectPath IN $projectPaths RETURN caller.projectPath AS projectPath, COUNT(r) AS cnt",
                paths));
        } catch (Exception e) {
            countQueryFailed = true;
            log.warn("[KG Batch Status] grouped relation count failed: {}", e.getMessage());
        }
        try {
            entryCounts.putAll(groupedCountByProjectPath(
                "MATCH (entry:EntryPoint) WHERE entry.projectPath IN $projectPaths RETURN entry.projectPath AS projectPath, count(entry) AS cnt",
                paths));
        } catch (Exception e) {
            countQueryFailed = true;
            log.warn("[KG Batch Status] grouped entry point count failed: {}", e.getMessage());
        }

        // 批量查询任务状态（1 次 SQLite，判断 generated/not_generated）
        Map<String, KnowledgeGraphTask> latestTaskByPath = new HashMap<>();
        try {
            List<KnowledgeGraphTask> tasks = taskService.getTaskStatus(paths);
            if (tasks != null) {
                for (KnowledgeGraphTask t : tasks) {
                    if (t != null && t.getProjectPath() != null) {
                        latestTaskByPath.put(normalizePath(t.getProjectPath()), t);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[KG Batch Status] batch task status failed: {}", e.getMessage());
        }

        for (String path : paths) {
            Map<String, Object> item = new HashMap<>();
            item.put("projectPath", path);
            long methodCount = methodCounts.getOrDefault(path, 0L);
            long relationCount = relationCounts.getOrDefault(path, 0L);
            long entryCount = entryCounts.getOrDefault(path, 0L);

            KnowledgeGraphTask task = latestTaskByPath.get(path);
            String status;
            if (task != null) {
                status = task.getStatus().toLowerCase();
            } else if (countQueryFailed) {
                // 计数查询失败时无法确定是否已生成，标记 unknown 而非「未生成」，避免误导
                status = "unknown";
            } else if (methodCount > 0 || relationCount > 0 || entryCount > 0) {
                status = "generated";
            } else {
                status = "not_generated";
            }

            item.put("status", status);
            item.put("methodNodeCount", methodCount);
            item.put("callRelationCount", relationCount);
            item.put("entryPointCount", entryCount);
            batchResult.add(item);
        }
        return ApiResponse.success(batchResult);
    }

    /**
     * 按 projectPath 分组统计数量（driver 直查，绕开 SDN 实体映射）。
     *
     * <p>批量状态查询需要一次 Cypher 返回每项目的 {@code projectPath} 与聚合列
     * {@code cnt} 两列。Spring Data Neo4j 7.x 的接口投影要求结果列是实体属性，
     * 聚合列 {@code cnt} 并非实体字段，走投影会抛
     * "Invalid property 'cnt' of bean class [...]"；走 Map 则抛
     * "Records with more than one value cannot be converted without a mapper"。
     * 因此这里直接用 Driver 执行 GROUP BY 查询并手动解析结果。
     *
     * @param cypher        形如 RETURN xxx.projectPath AS projectPath, count(...) AS cnt 的查询
     * @param projectPaths  已规范化的项目路径列表
     * @return projectPath → 计数
     */
    private Map<String, Long> groupedCountByProjectPath(String cypher, List<String> projectPaths) {
        Map<String, Long> counts = new HashMap<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var result = session.run(cypher, Map.of("projectPaths", projectPaths));
            while (result.hasNext()) {
                Record record = result.next();
                counts.put(record.get("projectPath").asString(""), record.get("cnt").asLong(0L));
            }
        }
        return counts;
    }

    /** 多仓查询作用域：显式 projectPath 收窄到该作用域（优先于 projectPaths），用于同名类/入口歧义消解。 */
    private static List<String> scopePaths(String projectPath, List<String> projectPaths) {
        if (projectPath != null && !projectPath.isBlank()) {
            return ProjectPathResolver.resolve(projectPath, null);
        }
        return ProjectPathResolver.resolve(null, projectPaths);
    }

    /** 候选方法是否跨多个仓库（同一仓库内的重载不算歧义）。 */
    private static boolean ambiguousAcrossRepos(List<MethodNode> matches) {
        return matches.stream()
                .map(MethodNode::getProjectPath)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .limit(2)
                .count() > 1;
    }

    private static String ambiguousMethodMessage(String className, String methodName, List<MethodNode> matches) {
        Map<String, String> candidates = new LinkedHashMap<>();
        for (MethodNode m : matches) {
            if (m.getProjectPath() != null) {
                candidates.putIfAbsent(m.getProjectPath(), m.getNodeId());
            }
        }
        return "多仓中存在同名方法 " + className + "#" + methodName
                + "，请用 projectPath 或 nodeId 指定目标仓库（命中：" + candidates + "）";
    }

    private static String ambiguousEntryMessage(String entryKey, List<EntryPointNode> matches) {
        Map<String, String> candidates = new LinkedHashMap<>();
        for (EntryPointNode e : matches) {
            if (e.getProjectPath() != null) {
                candidates.putIfAbsent(e.getProjectPath(), e.getEntryId());
            }
        }
        return "多仓中存在同入口标识 " + entryKey + "，请用 projectPath 指定目标仓库（命中：" + candidates + "）";
    }

    /**
     * 解析目标方法：支持 nodeId（优先，精确命中且校验作用域/类名一致）或 className+methodName；
     * className+methodName 在多个仓库命中同名方法时返回 400 歧义错误，不再静默取第一个仓库的结果。
     * 返回结果放在数组 [0]（方法命中）、[1]（解析后的作用域），错误响应放在 [2]。
     */
    private Object[] resolveScopedMethod(String className, String methodName, String projectPath,
                                         List<String> projectPaths, String nodeId, String logTag) {
        List<String> requestedPaths = scopePaths(projectPath, projectPaths);
        List<MethodNode> hits;
        if (nodeId != null && !nodeId.isBlank()) {
            MethodNode node = neo4jMethodNodeRepository.findByNodeId(nodeId).orElse(null);
            if (node == null) {
                return new Object[]{null, null, ApiResponse.error(404, "未找到方法: " + nodeId)};
            }
            List<String> paths = requestedPaths;
            if (!paths.isEmpty() && node.getProjectPath() != null && !paths.contains(node.getProjectPath())) {
                return new Object[]{null, null, ApiResponse.error(400, "方法节点不在查询作用域内: " + nodeId)};
            }
            if (className != null && !className.isBlank() && !className.equals(node.getClassName())) {
                return new Object[]{null, null, ApiResponse.error(400, "className 与 nodeId 指向的方法不一致")};
            }
            if (methodName != null && !methodName.isBlank() && !methodName.equals(node.getMethodName())) {
                return new Object[]{null, null, ApiResponse.error(400, "methodName 与 nodeId 指向的方法不一致")};
            }
            if (paths.isEmpty() && node.getProjectPath() != null) {
                paths = List.of(node.getProjectPath());
            }
            if (paths.isEmpty()) {
                return new Object[]{null, null, ApiResponse.error(400, "projectPath or projectPaths required")};
            }
            return new Object[]{List.of(node), paths, null};
        }
        if (className == null || className.isBlank() || methodName == null || methodName.isBlank()) {
            return new Object[]{null, null, ApiResponse.error(400, "className+methodName 或 nodeId 必填")};
        }
        List<String> paths = requestedPaths;
        if (paths.isEmpty()) {
            return new Object[]{null, null, ApiResponse.error(400, "projectPath or projectPaths required")};
        }
        List<MethodNode> nodes = neo4jMethodNodeRepository.findByProjectPathsAndClassName(paths, className);
        hits = nodes.stream().filter(n -> methodName.equals(n.getMethodName())).toList();
        if (hits.isEmpty()) {
            List<MethodNode> combined = neo4jMethodNodeRepository.findByProjectPathsAndClassNameAndMethodName(paths, className, methodName);
            hits = combined.stream().filter(n -> methodName.equals(n.getMethodName())).toList();
            if (hits.isEmpty()) {
                hits = combined;
            }
        }
        if (hits.isEmpty()) {
            List<MethodNode> fuzzy = neo4jMethodNodeRepository.findByProjectPathsAndClassNameContaining(paths, className);
            hits = fuzzy.stream().filter(n -> methodName.equals(n.getMethodName())).toList();
        }
        if (hits.isEmpty()) {
            return new Object[]{List.of(), paths, null};
        }
        if (ambiguousAcrossRepos(hits)) {
            log.info("[{}] 多仓同名方法歧义: {}#{} 命中 {}", logTag, className, methodName,
                    hits.stream().map(MethodNode::getNodeId).toList());
            return new Object[]{null, null, ApiResponse.error(400, ambiguousMethodMessage(className, methodName, hits))};
        }
        return new Object[]{hits, paths, null};
    }

    /**
     * 查询方法的所有上游信息（合并接口）
     * 返回: { rootEntries: [...], directCallers: [...] }
     * - rootEntries: 沿调用链向上回溯到的根入口点（HTTP/MQ/EVENT/SCHEDULED/LIFECYCLE/FEIGN 等）
     * - directCallers: 直接调用当前方法的一层调用方（含 callType/callLine）
     * GET /api/knowledge-graph/root-entries
     * 多仓契约：nodeId 精确指定方法；或 className+methodName + projectPath 收窄仓库；多个仓库同名且未消歧时返回 400。
     */
    @GetMapping("/root-entries")
    public ApiResponse<Map<String, Object>> getRootEntries(
            @RequestParam(required = false) String className,
            @RequestParam(required = false) String methodName,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String nodeId,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return rootEntries(className, methodName, projectPath, projectPaths, crossService, nodeId);
    }

    /** 项目内根入口（不跨服务）：内部调用方保持原语义。 */
    public ApiResponse<Map<String, Object>> getRootEntries(String className, String methodName, String projectPath,
                                                            List<String> projectPaths) {
        return rootEntries(className, methodName, projectPath, projectPaths, false, null);
    }

    /** 兼容旧签名（无 nodeId）。 */
    public ApiResponse<Map<String, Object>> getRootEntries(String className, String methodName, String projectPath,
                                                            List<String> projectPaths, boolean crossService) {
        return rootEntries(className, methodName, projectPath, projectPaths, crossService, null);
    }

    /**
     * @param crossService 是否沿跨服务弱依赖边（CALLS_REMOTE）反查：别的微服务隔着 Feign / Dubbo / HTTP / MQ
     *                     调进来的入口和直接调用方也带出来，各自标出所属服务
     */
    private ApiResponse<Map<String, Object>> rootEntries(String className, String methodName, String projectPath,
                                                         List<String> projectPaths, boolean crossService,
                                                         String nodeId) {
        List<Map<String, Object>> rootEntries = new ArrayList<>();
        List<Map<String, Object>> directCallers = new ArrayList<>();

        Object[] resolved = resolveScopedMethod(className, methodName, projectPath, projectPaths, nodeId, "KG RootEntries");
        @SuppressWarnings("unchecked")
        ApiResponse<Map<String, Object>> error = (ApiResponse<Map<String, Object>>) resolved[2];
        if (error != null) {
            return error;
        }
        @SuppressWarnings("unchecked")
        List<MethodNode> hits = (List<MethodNode>) resolved[0];
        @SuppressWarnings("unchecked")
        List<String> paths = (List<String>) resolved[1];
        MethodNode targetNode = hits.isEmpty() ? null : hits.get(0);
        if (targetNode != null) {
            className = targetNode.getClassName();
            methodName = targetNode.getMethodName();
        }
        log.info("[KG RootEntries] Searching for method: className={}, methodName={}, projectPaths={}, crossService={}",
                className, methodName, paths, crossService);

        if (targetNode == null) {
            log.warn("[KG RootEntries] Method not found: {}#{}", className, methodName);
            // 返回空结果而不是 404，让前端可以显示没有找到的状态
            Map<String, Object> result = new HashMap<>();
            result.put("rootEntries", rootEntries);
            result.put("directCallers", directCallers);
            return ApiResponse.success(result);
        }

        log.info("[KG RootEntries] Found method: nodeId={}, projectPath={}", targetNode.getNodeId(), targetNode.getProjectPath());

        Set<String> seenEntryIds = new HashSet<>();
        Set<String> seenCallerIds = new HashSet<>();
        Set<String> services = new LinkedHashSet<>();
        XsContext xs = xsContext(crossService);

        // 1. 根入口点
        if (crossService) {
            // 同一个方法既有 HTTP 入口又登记了机机接口契约时是同一个端点，按方法去重、HTTP 入口优先
            Map<String, Neo4jMethodNodeRepository.CrossServiceEntryPointInfo> byMethod = new LinkedHashMap<>();
            for (Neo4jMethodNodeRepository.CrossServiceEntryPointInfo entry
                    : neo4jMethodNodeRepository.findEntryPointsCallingMethodCrossService(targetNode.getNodeId())) {
                String key = entry.projectPath() + "|" + entry.methodNodeId();
                Neo4jMethodNodeRepository.CrossServiceEntryPointInfo prev = byMethod.get(key);
                if (prev == null || (!"HTTP".equals(prev.entryType()) && "HTTP".equals(entry.entryType()))) {
                    byMethod.put(key, entry);
                }
            }
            for (Neo4jMethodNodeRepository.CrossServiceEntryPointInfo entry : byMethod.values()) {
                if (!seenEntryIds.add(entry.entryId())) continue;
                boolean remote = entry.projectPath() != null && !entry.projectPath().equals(targetNode.getProjectPath());
                String service = entry.serviceName() != null ? entry.serviceName() : xs.serviceOf(entry.projectPath());
                services.add(service);
                Map<String, Object> info = new HashMap<>();
                info.put("entryId", entry.entryId());
                info.put("entryType", entry.entryType());
                info.put("entryKey", entry.entryKey());
                info.put("projectPath", entry.projectPath());
                info.put("serviceName", service);
                info.put("crossService", remote);
                rootEntries.add(info);
            }
        } else {
            List<Neo4jMethodNodeRepository.EntryPointInfo> entries =
                neo4jMethodNodeRepository.findEntryPointsCallingMethodByPaths(targetNode.getNodeId(), paths);
            for (Neo4jMethodNodeRepository.EntryPointInfo entry : entries) {
                if (seenEntryIds.add(entry.entryId())) {
                    Map<String, Object> info = new HashMap<>();
                    info.put("entryId", entry.entryId());
                    info.put("entryType", entry.entryType());
                    info.put("entryKey", entry.entryKey());
                    rootEntries.add(info);
                }
            }
        }

        // 2. 直接调用方
        // dispatch 边已物化为 CALLS，findCallersWithRelation 会自动返回
        // FEIGN_BRIDGE caller（feign→local 反向），无需额外 Feign 穿透
        List<Neo4jMethodNodeRepository.CallerWithRelation> relations =
            neo4jMethodNodeRepository.findCallersWithRelation(targetNode.getNodeId());
        for (Neo4jMethodNodeRepository.CallerWithRelation relation : relations) {
            if (seenCallerIds.add(relation.callerId())) {
                Map<String, Object> callerInfo = new HashMap<>();
                callerInfo.put("callerId", relation.callerId());
                callerInfo.put("callerClassName", relation.callerClassName());
                callerInfo.put("callerMethodName", relation.callerMethodName());
                callerInfo.put("callType", relation.callType());
                callerInfo.put("callLine", relation.callLine());
                directCallers.add(callerInfo);
            }
        }
        // 2b. 跨服务的直接调用方：隔着机机接口调进来的方法，标出协议与置信度
        if (crossService) {
            for (Map<String, Object> row : crossServiceFactReader.remoteCallers(targetNode.getNodeId())) {
                String callerId = str(row.get("otherId"));
                if (callerId == null || !seenCallerIds.add(callerId)) continue;
                String service = xs.serviceOf(str(row.get("projectPath")));
                services.add(service);
                Map<String, Object> callerInfo = new HashMap<>();
                callerInfo.put("callerId", callerId);
                callerInfo.put("callerClassName", row.get("className"));
                callerInfo.put("callerMethodName", row.get("methodName"));
                callerInfo.put("callType", row.get("protocol"));
                callerInfo.put("callLine", intOf(row.get("callLine")));
                callerInfo.put("confidence", row.get("confidence"));
                callerInfo.put("targetService", row.get("targetService"));
                callerInfo.put("evidence", row.get("evidence"));
                callerInfo.put("projectPath", row.get("projectPath"));
                callerInfo.put("serviceName", service);
                callerInfo.put("crossService", true);
                directCallers.add(callerInfo);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("rootEntries", rootEntries);
        result.put("directCallers", directCallers);
        result.put("crossService", crossService);
        result.put("services", new ArrayList<>(services));

        log.info("[KG RootEntries] {}#{} -> {} entries, {} callers, crossService={}",
                className, methodName, rootEntries.size(), directCallers.size(), crossService);
        return ApiResponse.success(result);
    }

    /**
     * 查询方法的完整下游调用树（递归，含 depth）
     * 内部解析 className+methodName → nodeId，复用 buildDownstreamGraph
     * GET /api/knowledge-graph/callees-tree
     */
    @GetMapping("/callees-tree")
    public ApiResponse<CallChainGraphResponse> getCalleesTree(
            @RequestParam(required = false) String className,
            @RequestParam(required = false) String methodName,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String nodeId,
            @RequestParam(defaultValue = "10") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return calleesTree(className, methodName, projectPath, projectPaths, maxDepth, crossService, nodeId);
    }

    /** 项目内调用链（不跟跨服务弱依赖边）：内部调用方（架构图、智能体工具）保持原语义。 */
    public ApiResponse<CallChainGraphResponse> getCalleesTree(String className, String methodName, String projectPath,
                                                               List<String> projectPaths, int maxDepth) {
        return calleesTree(className, methodName, projectPath, projectPaths, maxDepth, false, null);
    }

    /** 兼容旧签名（无 nodeId）。 */
    public ApiResponse<CallChainGraphResponse> getCalleesTree(String className, String methodName, String projectPath,
                                                               List<String> projectPaths, int maxDepth, boolean crossService) {
        return calleesTree(className, methodName, projectPath, projectPaths, maxDepth, crossService, null);
    }

    /** 带 nodeId 的新签名（多仓消歧）。 */
    public ApiResponse<CallChainGraphResponse> getCalleesTree(String className, String methodName, String projectPath,
                                                               List<String> projectPaths, int maxDepth, boolean crossService,
                                                               String nodeId) {
        return calleesTree(className, methodName, projectPath, projectPaths, maxDepth, crossService, nodeId);
    }

    private ApiResponse<CallChainGraphResponse> calleesTree(String className, String methodName, String projectPath,
                                                             List<String> projectPaths, int maxDepth, boolean crossService,
                                                             String nodeId) {
        Object[] resolved = resolveScopedMethod(className, methodName, projectPath, projectPaths, nodeId, "KG CalleesTree");
        @SuppressWarnings("unchecked")
        ApiResponse<CallChainGraphResponse> error = (ApiResponse<CallChainGraphResponse>) resolved[2];
        if (error != null) {
            return error;
        }
        @SuppressWarnings("unchecked")
        List<MethodNode> exactHits = (List<MethodNode>) resolved[0];
        @SuppressWarnings("unchecked")
        List<String> paths = (List<String>) resolved[1];
        MethodNode startNode = exactHits.isEmpty() ? null : exactHits.get(0);
        if (startNode != null) {
            className = startNode.getClassName();
            methodName = startNode.getMethodName();
        }
        log.info("[KG CalleesTree] Searching for method: className={}, methodName={}, projectPaths={}",
                className, methodName, paths);

        // 如果还是没找到，尝试通过 EntryPoint 查找
        if (startNode == null) {
            log.info("[KG CalleesTree] Still not found, trying to find via EntryPoint");
            List<EntryPointNode> entryPoints = neo4jEntryPointNodeRepository.findByProjectPaths(paths);
            for (EntryPointNode ep : entryPoints) {
                if (ep.getMethodNodeId() != null) {
                    // 检查是否匹配 className.methodName
                    if (ep.getMethodNodeId().contains(className) && ep.getMethodNodeId().contains(methodName)) {
                        Optional<MethodNode> foundByEntry = neo4jMethodNodeRepository.findByNodeId(ep.getMethodNodeId());
                        if (foundByEntry.isPresent()) {
                            startNode = foundByEntry.get();
                            log.info("[KG CalleesTree] Found method via EntryPoint: nodeId={}, entryKey={}",
                                startNode.getNodeId(), ep.getEntryKey());
                            break;
                        }
                    }
                }
            }
        }

        // 如果还是没找到，尝试通过方法名模糊搜索（不限制类名）
        if (startNode == null) {
            log.info("[KG CalleesTree] Still not found, trying fuzzy methodName search");
            final String lookupMethodName = methodName;
            List<MethodNode> methodNodes = neo4jMethodNodeRepository.findByProjectPaths(paths);
            startNode = methodNodes.stream()
                .filter(n -> n.getMethodName().equals(lookupMethodName))
                .findFirst()
                .orElse(null);
            if (startNode != null) {
                log.info("[KG CalleesTree] Found method by fuzzy methodName search: nodeId={}, className={}",
                    startNode.getNodeId(), startNode.getClassName());
            }
        }

        if (startNode == null) {
            log.warn("[KG CalleesTree] Method not found: {}#{}", className, methodName);
            // 输出诊断信息
            List<MethodNode> allNodes = neo4jMethodNodeRepository.findByProjectPaths(paths);
            log.info("[KG CalleesTree] Total {} method nodes in project, some samples: {}", allNodes.size(),
                allNodes.stream().limit(10).map(n -> n.getClassName() + "#" + n.getMethodName()).collect(Collectors.toList()));
            // 返回空图而不是 404，让前端可以显示没有找到的状态
            CallChainGraphResponse emptyResponse = CallChainGraphResponse.builder()
                .entryId(null)
                .entryType("METHOD")
                .entryKey(className + "." + methodName)
                .maxDepth(0)
                .totalNodes(0)
                .nodes(new ArrayList<>())
                .edges(new ArrayList<>())
                .cycles(new ArrayList<>())
                .cycleCount(0)
                .nodesInCycle(new HashSet<>())
                .build();
            return ApiResponse.success(emptyResponse);
        }

        log.info("[KG CalleesTree] Found method: nodeId={}, projectPath={}", startNode.getNodeId(), startNode.getProjectPath());

        String resolvedPath = startNode.getProjectPath();
        List<GraphNode> graphNodes = new ArrayList<>();
        List<GraphEdge> graphEdges = new ArrayList<>();
        Set<String> visitedNodes = new HashSet<>();
        Set<String> nodesInCycle = new HashSet<>();
        List<CallCycleInfo> cycles = new ArrayList<>();

        XsContext xs = xsContext(crossService);
        ChainBudget budget = new ChainBudget();
        buildDownstreamGraph(startNode.getNodeId(), xs, 0, maxDepth,
            visitedNodes, graphNodes, graphEdges, nodesInCycle, cycles, null, new HashSet<>(), budget);

        CallChainGraphResponse response = graphResponse(startNode.getNodeId(), "METHOD",
                className + "." + methodName, "DOWNSTREAM", graphNodes, graphEdges, cycles, nodesInCycle, xs, budget);

        log.info("[KG CalleesTree] {}#{} -> {} nodes, maxDepth={}",
            className, methodName, graphNodes.size(), response.getMaxDepth());
        return ApiResponse.success(response);
    }

    /**
     * 获取项目下所有不同的入口类型列表
     */
    @GetMapping("/entry-types")
    public ApiResponse<List<String>> getDistinctEntryTypes(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {

        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<String> types = neo4jEntryPointNodeRepository.findDistinctEntryTypesByProjectPaths(paths);
        return ApiResponse.success(types);
    }

    /**
     * 查询入口点列表（支持按入口类型与关键字过滤）
     */
    @GetMapping("/entry-points")
    public ApiResponse<Map<String, Object>> getEntryPoints(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String entryType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String keyword) {

        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        // Normalize entryType alias: MCP/frontend uses "CONTROLLER"/"MQ"/"MQ_LISTENER" while Neo4j stores "HTTP"/"MQ_CONSUMER"
        String resolvedType = normalizeEntryType(entryType);
        String trimmedKeyword = keyword != null && !keyword.isBlank() ? keyword.trim() : null;

        long skip = (long) (page - 1) * pageSize;
        var neo4jEntryPoints = neo4jEntryPointNodeRepository.findByProjectPathsFilteredPaged(
                paths, resolvedType, trimmedKeyword, skip, pageSize);
        long total = neo4jEntryPointNodeRepository.countByProjectPathsFiltered(
                paths, resolvedType, trimmedKeyword);

        List<Map<String, Object>> items = new ArrayList<>();
        for (var ep : neo4jEntryPoints) {
            Map<String, Object> map = new HashMap<>();
            map.put("nodeId", ep.getEntryId());
            map.put("entryType", ep.getEntryType());
            map.put("entryKey", ep.getEntryKey());
            map.put("entryInfo", ep.getEntryInfo());
            map.put("methodNodeId", ep.getMethodNodeId());
            map.put("projectPath", ep.getProjectPath());
            map.put("briefDescription", ep.getBriefDescription());
            map.put("detailedDescription", ep.getDetailedDescription());
            map.put("serviceName", ep.getServiceName());
            items.add(map);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        return ApiResponse.success(result);
    }

    @Override
    public ApiResponse<Map<String, Object>> getEntryPoints(
            String projectPath, List<String> projectPaths, String entryType, int page, int pageSize) {
        return getEntryPoints(projectPath, projectPaths, entryType, page, pageSize, null);
    }

    public static String normalizeEntryType(String entryType) {
        if (entryType == null || entryType.isBlank()) return null;
        return switch (entryType.trim().toUpperCase()) {
            case "CONTROLLER" -> "HTTP";
            case "MQ", "MQ_LISTENER" -> "MQ_CONSUMER";
            case "ALL" -> null;
            default -> entryType.trim();
        };
    }

    /**
     * 解析 DTO 类的字段 schema（供 APM 调试 RequestBody 表单使用）。
     *
     * <p>GET /api/knowledge-graph/type/schema?className=X&projectPath=Y
     *
     * <p>className 可传简单名（如 "UserDto"）或全限定名（如 "com.example.UserDto"）。
     * 返回 null 表示找不到源码、不是 POJO 或解析失败 —— 前端应回退到普通 JSON 编辑器。
     */
    @GetMapping("/type/schema")
    public ApiResponse<DtoSchemaResolver.DtoSchema> getTypeSchema(
            @RequestParam String className,
            @RequestParam String projectPath) {
        projectPath = ProjectPathResolver.resolveSingle(projectPath, null);
        DtoSchemaResolver.DtoSchema schema = dtoSchemaResolver.resolve(className, projectPath);
        return ApiResponse.success(schema);
    }

    // ============================================================
    // 新增 API：调用链查询（替代调用链分析功能）
    // ============================================================

    /**
     * 根据入口标识查询完整调用链（如 URI）
     * 使用 Neo4j 图遍历替代预计算的调用链表
     */
    @GetMapping("/call-chain/by-key")
    public ApiResponse<Map<String, Object>> getCallChainByKey(
            @RequestParam String entryKey,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        return getCallChainByKey(entryKey, projectPath, projectPaths, true);
    }

    /**
     * @param crossService 是否沿跨服务弱依赖边（CALLS_REMOTE）继续展开：链路里会出现被调到的别的微服务的方法，
     *                     节点带 projectPath / serviceName，边带 remote / confidence / targetService
     */
    public ApiResponse<Map<String, Object>> getCallChainByKey(String entryKey, String projectPath, List<String> projectPaths,
                                                               boolean crossService) {

        List<String> paths = scopePaths(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        List<EntryPointNode> entryHits = neo4jEntryPointNodeRepository.findByProjectPathsAndEntryKey(paths, entryKey);
        if (entryHits.stream().map(EntryPointNode::getProjectPath).filter(java.util.Objects::nonNull).distinct().limit(2).count() > 1) {
            return ApiResponse.error(400, ambiguousEntryMessage(entryKey, entryHits));
        }

        int maxDepth = 50;
        ChainTraversal traversal = traverseCallChain(entryKey, paths, maxDepth, crossService);
        if (traversal.nodes().isEmpty()) {
            return ApiResponse.error(404, "未找到入口: " + entryKey);
        }

        log.info("[KG CallChain] entryKey={}, nodes={}, edges={}, crossService={}",
                entryKey, traversal.nodes().size(), traversal.edges().size(), crossService);

        // 构建链路视图
        Map<String, Object> result = buildChainViewFromNeo4j(traversal, entryKey, xsContext(crossService));
        return ApiResponse.success(result);
    }

    /**
     * 根据入口类型查询所有调用链
     * 使用 Neo4j 入口点查询 + 图遍历
     */
    public ApiResponse<List<Map<String, Object>>> getCallChainsByType(
            String entryType,
            String projectPath,
            List<String> projectPaths,
            boolean crossService) {

        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<Map<String, Object>> results = new ArrayList<>();
        int maxDepth = 50;
        XsContext xs = xsContext(crossService);

        List<EntryPointNode> entryPoints = neo4jEntryPointNodeRepository
            .findByProjectPathsAndEntryType(paths, entryType);

        for (EntryPointNode ep : entryPoints) {
            ChainTraversal traversal = traverseCallChain(ep.getEntryKey(), List.of(ep.getProjectPath()), maxDepth, crossService);
            if (!traversal.nodes().isEmpty()) {
                results.add(buildChainViewFromNeo4j(traversal, ep.getEntryKey(), xs));
            }
        }

        return ApiResponse.success(results);
    }

    /**
     * 反向查询：哪些入口会调用指定方法
     * 使用 Neo4j 反向图遍历
     */
    public ApiResponse<List<Map<String, Object>>> getCallChainsAffecting(
            String className,
            String methodName,
            String projectPath,
            List<String> projectPaths,
            boolean crossService) {
        return getCallChainsAffecting(className, methodName, projectPath, projectPaths, crossService, null);
    }

    /** 带 nodeId 的新签名（多仓消歧）：nodeId 精确指定方法；或 projectPath 收窄仓库；同名方法跨多仓且未消歧返回 400。 */
    public ApiResponse<List<Map<String, Object>>> getCallChainsAffecting(
            String className,
            String methodName,
            String projectPath,
            List<String> projectPaths,
            boolean crossService,
            String nodeId) {

        List<Map<String, Object>> results = new ArrayList<>();
        Object[] resolved = resolveScopedMethod(className, methodName, projectPath, projectPaths, nodeId, "KG Affecting");
        @SuppressWarnings("unchecked")
        ApiResponse<List<Map<String, Object>>> error = (ApiResponse<List<Map<String, Object>>>) resolved[2];
        if (error != null) {
            return error;
        }
        @SuppressWarnings("unchecked")
        List<MethodNode> nodes = (List<MethodNode>) resolved[0];
        @SuppressWarnings("unchecked")
        List<String> paths = (List<String>) resolved[1];

        log.info("[KG Affecting] Query: className={}, methodName={}, projectPaths={}, crossService={}",
                className, methodName, paths, crossService);

        XsContext xs = xsContext(crossService);
        int maxDepth = 50;

        for (MethodNode node : nodes) {
            if (crossService) {
                // 跨服务：别的微服务隔着 Feign / Dubbo / HTTP / MQ 调进来的入口也算受影响，不限定在 projectPaths 里。
                // 每个入口按它自己所属的项目展开（入口可能在别的项目里）
                for (Neo4jMethodNodeRepository.CrossServiceEntryPointInfo entry
                        : neo4jMethodNodeRepository.findEntryPointsCallingMethodCrossService(node.getNodeId())) {
                    String entryProject = entry.projectPath() != null ? entry.projectPath() : node.getProjectPath();
                    ChainTraversal traversal = traverseCallChain(entry.entryKey(), List.of(entryProject), maxDepth, true);
                    if (!traversal.nodes().isEmpty()) {
                        Map<String, Object> view = buildChainViewFromNeo4j(traversal, entry.entryKey(), xs);
                        view.put("affectedMethodNodeId", node.getNodeId());
                        results.add(view);
                    }
                }
                continue;
            }

            // 项目内：dispatch 边已物化为 CALLS，findEntryPointsCallingMethodByPaths
            // 通过 (entry)-[:CALLS*]->(target) 自动穿透 FEIGN_BRIDGE 边，无需额外反向查找
            List<Neo4jMethodNodeRepository.EntryPointInfo> callingEntries =
                neo4jMethodNodeRepository.findEntryPointsCallingMethodByPaths(node.getNodeId(), paths);

            for (Neo4jMethodNodeRepository.EntryPointInfo entry : callingEntries) {
                ChainTraversal traversal = traverseCallChain(entry.entryKey(), List.of(node.getProjectPath()), maxDepth, false);
                if (!traversal.nodes().isEmpty()) {
                    results.add(buildChainViewFromNeo4j(traversal, entry.entryKey(), xs));
                }
            }
        }

        log.info("[KG Affecting] Returning {} results", results.size());
        return ApiResponse.success(results);
    }

    /** 项目内受影响入口（不跨服务）：内部调用方保持原语义。 */
    public ApiResponse<List<Map<String, Object>>> getCallChainsAffecting(String className, String methodName, String projectPath,
                                                                         List<String> projectPaths) {
        return getCallChainsAffecting(className, methodName, projectPath, projectPaths, false);
    }

    /**
     * 查询接口的所有实现类
     */
    public ApiResponse<List<String>> getImplementations(
            String interfaceName,
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<String> implementations = neo4jMethodNodeRepository.findImplementationsByInterface(interfaceName, paths);
        return ApiResponse.success(implementations);
    }

    // ============================================================
    // 新增 API：向下调用链查询、DAG图数据、环检测
    // ============================================================

    /**
     * 向下调用链查询
     * GET /api/knowledge-graph/call-chain/downstream
     * 参数: nodeId (必填), projectPath (必填), maxDepth (可选，默认10)
     */
    public ApiResponse<CallChainGraphResponse> getDownstreamCallChain(
            String nodeId,
            String projectPath,
            List<String> projectPaths,
            int maxDepth,
            boolean crossService) {
        return methodChain(nodeId, projectPath, projectPaths, maxDepth, crossService, "DOWNSTREAM");
    }

    /**
     * 向上调用链查询：从某个方法往上追溯调用者，一直到入口；跨服务时别的微服务隔着 Feign / Dubbo / HTTP / MQ
     * 调进来的调用方也会被追溯到（影响面分析的跨服务入口就靠这个）。
     * GET /api/knowledge-graph/call-chain/upstream
     * 参数: nodeId (必填), projectPath (必填), maxDepth (可选，默认10), crossService (可选，默认 true)
     */
    @GetMapping("/call-chain/upstream")
    public ApiResponse<CallChainGraphResponse> getUpstreamCallChain(
            @RequestParam String nodeId,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "10") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        return methodChain(nodeId, projectPath, projectPaths, maxDepth, crossService, "UPSTREAM");
    }

    /** 项目内下游调用链（不跟跨服务弱依赖边）：内部调用方保持原语义。 */
    public ApiResponse<CallChainGraphResponse> getDownstreamCallChain(String nodeId, String projectPath,
                                                                       List<String> projectPaths, int maxDepth) {
        return methodChain(nodeId, projectPath, projectPaths, maxDepth, false, "DOWNSTREAM");
    }

    /** 从某个方法出发的调用链图：方向为 DOWNSTREAM 时往下，UPSTREAM 时往上（节点深度用负值）。 */
    private ApiResponse<CallChainGraphResponse> methodChain(String nodeId, String projectPath, List<String> projectPaths,
                                                             int maxDepth, boolean crossService, String direction) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        String resolvedPath = paths.get(0);

        log.info("[KG {}] Query: nodeId={}, projectPath={}, maxDepth={}, crossService={}",
                direction, nodeId, resolvedPath, maxDepth, crossService);

        // 查找起始节点：Method 或跨层节点（ApiClient / EntryPoint / Component），都不是才 404
        Optional<MethodNode> startNodeOpt = neo4jMethodNodeRepository.findByNodeId(nodeId);
        String startType;
        String startLabel;
        if (startNodeOpt.isPresent()) {
            MethodNode startNode = startNodeOpt.get();
            startType = "METHOD";
            startLabel = startNode.getClassName() + "." + startNode.getMethodName();
        } else {
            StartInfo cross = crossLayerStartInfo(nodeId);
            if (cross == null) {
                return ApiResponse.error(404, "未找到方法节点: " + nodeId);
            }
            startType = cross.type();
            startLabel = cross.label();
        }

        // 构建调用链图
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();
        Set<String> visitedNodes = new HashSet<>();
        Set<String> nodesInCycle = new HashSet<>();
        List<CallCycleInfo> cycles = new ArrayList<>();
        XsContext xs = xsContext(crossService);

        // 递归遍历调用链
        ChainBudget budget = new ChainBudget();
        if ("UPSTREAM".equals(direction)) {
            buildUpstreamGraph(nodeId, xs, 0, maxDepth, visitedNodes, nodes, edges, nodesInCycle, null, new HashSet<>(), budget);
        } else {
            buildDownstreamGraph(nodeId, xs, 0, maxDepth, visitedNodes, nodes, edges, nodesInCycle, cycles, null, new HashSet<>(), budget);
        }

        CallChainGraphResponse response = graphResponse(nodeId, startType,
                startLabel, direction, nodes, edges, cycles, nodesInCycle, xs, budget);

        return ApiResponse.success(response);
    }

    /** 跨层节点作为调用链起点的信息（ApiClient / EntryPoint / Component）；都不是返回 null。 */
    private record StartInfo(String type, String label) {}

    private StartInfo crossLayerStartInfo(String nodeId) {
        Optional<ApiClientNode> client = neo4jApiClientNodeRepository.findById(nodeId);
        if (client.isPresent()) {
            ApiClientNode a = client.get();
            return new StartInfo("ApiClient", a.getUrl());
        }
        Optional<EntryPointNode> entry = neo4jEntryPointNodeRepository.findByEntryId(nodeId);
        if (entry.isPresent()) {
            EntryPointNode e = entry.get();
            return new StartInfo(e.getEntryType() != null ? e.getEntryType() : "EntryPoint", e.getEntryKey());
        }
        Optional<ComponentNode> component = neo4jComponentNodeRepository.findById(nodeId);
        if (component.isPresent()) {
            ComponentNode c = component.get();
            return new StartInfo("Component", c.getComponentName());
        }
        return null;
    }

    /** 调用链图响应：补上方向、是否跨服务、涉及的服务、跨服务边数。 */
    private CallChainGraphResponse graphResponse(String entryId, String entryType, String entryKey, String direction,
                                                 List<GraphNode> nodes, List<GraphEdge> edges, List<CallCycleInfo> cycles,
                                                 Set<String> nodesInCycle, XsContext xs, ChainBudget budget) {
        List<String> services = nodes.stream()
            .map(GraphNode::getServiceName)
            .filter(Objects::nonNull)
            .distinct()
            .collect(Collectors.toList());
        return CallChainGraphResponse.builder()
            .entryId(entryId)
            .entryType(entryType)
            .entryKey(entryKey)
            .maxDepth(nodes.stream().mapToInt(n -> n.getDepth() != null ? Math.abs(n.getDepth()) : 0).max().orElse(0))
            .totalNodes(nodes.size())
            .nodes(nodes)
            .edges(edges)
            .cycles(cycles)
            .cycleCount(cycles.size())
            .nodesInCycle(nodesInCycle)
            .direction(direction)
            .crossService(xs.crossService())
            .services(services)
            .remoteEdgeCount((int) edges.stream().filter(e -> Boolean.TRUE.equals(e.getRemote())).count())
            .truncated(budget.truncated)
            .build();
    }

    /**
     * DAG图数据查询
     * GET /api/knowledge-graph/call-chain/graph
     * 使用递归遍历，确保完整的调用链深度
     */
    @GetMapping("/call-chain/graph")
    public ApiResponse<CallChainGraphResponse> getCallChainGraph(
            @RequestParam String entryKey,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "true") boolean includeCycles,
            @RequestParam(defaultValue = "50") int maxDepth,
            @RequestParam(defaultValue = "true") boolean crossService) {
        long startTime = System.currentTimeMillis();
        List<String> paths = scopePaths(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        log.info("[KG Graph] Query: entryKey={}, projectPaths={}, includeCycles={}, maxDepth={}, crossService={}",
                entryKey, paths, includeCycles, maxDepth, crossService);

        // 首先找到入口点对应的方法节点（跨所有项目路径搜索）
        List<EntryPointNode> entryPoints = neo4jEntryPointNodeRepository.findByProjectPathsAndEntryKey(paths, entryKey);
        if (entryPoints.isEmpty()) {
            log.warn("[KG Graph] EntryPoint not found: entryKey={}, projectPaths={}", entryKey, paths);
            return ApiResponse.error(404, "未找到入口: " + entryKey);
        }
        if (entryPoints.stream().map(EntryPointNode::getProjectPath).filter(java.util.Objects::nonNull).distinct().limit(2).count() > 1) {
            return ApiResponse.error(400, ambiguousEntryMessage(entryKey, entryPoints));
        }

        EntryPointNode entryPoint = entryPoints.get(0);
        String methodNodeId = entryPoint.getMethodNodeId();

        // 查找起始方法节点
        Optional<MethodNode> startNodeOpt = neo4jMethodNodeRepository.findByNodeId(methodNodeId);
        if (startNodeOpt.isEmpty()) {
            log.warn("[KG Graph] Method node not found: nodeId={}", methodNodeId);
            return ApiResponse.error(404, "未找到方法节点: " + methodNodeId);
        }

        MethodNode startNode = startNodeOpt.get();

        // 使用递归遍历构建调用链图（与原来的方式一致）
        List<GraphNode> nodes = new ArrayList<>();
        List<GraphEdge> edges = new ArrayList<>();
        Set<String> visitedNodes = new HashSet<>();
        Set<String> nodesInCycle = new HashSet<>();
        List<CallCycleInfo> cycles = new ArrayList<>();
        XsContext xs = xsContext(crossService);

        // 递归遍历调用链（跟 CALLS；开启跨服务时同时跟 CALLS_REMOTE，进到被调服务后继续往下）
        ChainBudget budget = new ChainBudget();
        buildDownstreamGraph(methodNodeId, xs, 0, maxDepth, visitedNodes, nodes, edges, nodesInCycle, cycles, null, new HashSet<>(), budget);

        // 检测环
        if (includeCycles) {
            detectCyclesInGraph(nodes, edges, cycles, nodesInCycle);
        }

        long costTime = System.currentTimeMillis() - startTime;
        log.info("[KG Graph] Complete: nodes={}, edges={}, remoteEdges={}, cycles={}, cost={}ms (recursive traversal)",
                nodes.size(), edges.size(),
                edges.stream().filter(e -> Boolean.TRUE.equals(e.getRemote())).count(),
                cycles.size(), costTime);

        // 构建响应
        CallChainGraphResponse response = graphResponse(methodNodeId, entryPoint.getEntryType(), entryKey,
                "DOWNSTREAM", nodes, edges, cycles, nodesInCycle, xs, budget);

        return ApiResponse.success(response);
    }

    /** 项目内入口调用链图（不跟跨服务弱依赖边）：内部调用方保持原语义。 */
    public ApiResponse<CallChainGraphResponse> getCallChainGraph(String entryKey, String projectPath, List<String> projectPaths,
                                                                 boolean includeCycles, int maxDepth) {
        return getCallChainGraph(entryKey, projectPath, projectPaths, includeCycles, maxDepth, false);
    }

    /**
     * 环检测
     * GET /api/knowledge-graph/cycles/detect
     * 参数: projectPath (必填), entryKey (可选), nodeId (可选)
     */
    public ApiResponse<Map<String, Object>> detectCycles(
            String projectPath,
            List<String> projectPaths,
            String entryKey,
            String nodeId) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        log.info("[KG Cycles] Detect: projectPaths={}, entryKey={}, nodeId={}", paths, entryKey, nodeId);

        List<Neo4jMethodNodeRepository.CallRelationWithNodes> relations;
        Set<String> targetNodes = new HashSet<>();

        // 根据过滤条件获取调用关系 - 使用 Neo4j
        if (entryKey != null && !entryKey.isEmpty()) {
            // 根据入口Key过滤 - 使用 Neo4j 图遍历获取节点（环检测只看项目内的 CALLS 边）
            int maxDepth = 50;
            Set<String> entryNodeIds = traverseCallChain(entryKey, paths, maxDepth, false).nodes().stream()
                .map(ChainNode::nodeId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
            targetNodes.addAll(entryNodeIds);
            relations = neo4jMethodNodeRepository.findAllCallRelationsByProjectPaths(paths).stream()
                .filter(r -> entryNodeIds.contains(r.callerId()) || entryNodeIds.contains(r.calleeId()))
                .collect(Collectors.toList());
        } else if (nodeId != null && !nodeId.isEmpty()) {
            // 根据节点ID过滤
            targetNodes.add(nodeId);
            List<Neo4jMethodNodeRepository.CalleeWithRelation> outgoing = neo4jMethodNodeRepository.findCalleesWithRelation(nodeId);
            List<Neo4jMethodNodeRepository.CallerWithRelation> incoming = neo4jMethodNodeRepository.findCallersWithRelation(nodeId);
            relations = new ArrayList<>();
            // 转换为 CallRelationWithNodes
            for (Neo4jMethodNodeRepository.CalleeWithRelation r : outgoing) {
                relations.add(new Neo4jMethodNodeRepository.CallRelationWithNodes(
                    nodeId, null, null,
                    r.calleeId(), r.calleeClassName(), r.calleeMethodName(),
                    r.callType(), r.callLine(), r.bridgeType(), r.sqlId(), r.targetService(), r.targetEndpoint()
                ));
                targetNodes.add(r.calleeId());
            }
            for (Neo4jMethodNodeRepository.CallerWithRelation r : incoming) {
                relations.add(new Neo4jMethodNodeRepository.CallRelationWithNodes(
                    r.callerId(), r.callerClassName(), r.callerMethodName(),
                    nodeId, null, null,
                    r.callType(), r.callLine(), r.bridgeType(), r.sqlId(), r.targetService(), r.targetEndpoint()
                ));
                targetNodes.add(r.callerId());
            }
        } else {
            // 获取项目所有调用关系 - 使用 Neo4j
            relations = neo4jMethodNodeRepository.findAllCallRelationsByProjectPaths(paths);
        }

        // 构建图并检测环
        List<CallCycleInfo> cycles = new ArrayList<>();
        Set<String> affectedMethods = new HashSet<>();

        detectCyclesFromNeo4jRelations(relations, cycles, affectedMethods);

        Map<String, Object> result = new HashMap<>();
        result.put("totalCycles", cycles.size());
        result.put("cycles", cycles);
        result.put("affectedMethods", new ArrayList<>(affectedMethods));

        return ApiResponse.success(result);
    }

    // ============================================================
    // 私有辅助方法
    // ============================================================

    /**
     * 递归构建向下调用链图。
     *
     * <p>去重与防环分离：
     * <ul>
     *   <li>{@code visitedNodes} 全局去重——同一方法只出现一次（深度取首次路径），保证 node.id 唯一
     *       （前端 FlowDag/dagre/mergeGraphs 依赖 id 唯一）；
     *   <li>{@code pathAncestors} 当前递归路径——重访节点在路径上才是真环（标记环节点+回边），
     *       跨分支重访（菱形汇合）只是共享，不标环。</li>
     * <p>跨服务：{@code xs.crossService()} 为 true 时同时跟 {@code CALLS_REMOTE} 弱依赖边——被调到的别的微服务的方法
     * 出现在同一张图里（节点带 projectPath / serviceName，边带 remote / confidence / targetService），
     * 进到被调服务后继续沿它的 CALLS 往下，调用链不再断在 Feign / Dubbo 代理方法上。
     */
    private void buildDownstreamGraph(String nodeId, XsContext xs, int currentDepth, int maxDepth,
                                      Set<String> visitedNodes, List<GraphNode> nodes, List<GraphEdge> edges,
                                      Set<String> nodesInCycle, List<CallCycleInfo> cycles,
                                      String incomingCallType, Set<String> pathAncestors, ChainBudget budget) {
        if (budget.truncated) {
            return;
        }
        if (nodes.size() >= CHAIN_GRAPH_MAX_NODES || edges.size() >= CHAIN_GRAPH_MAX_EDGES) {
            budget.truncated = true;
            log.warn("[KG ChainGraph] 图已达预算上限（nodes={} edges={}），截断剩余展开", nodes.size(), edges.size());
            return;
        }
        if (currentDepth > maxDepth) {
            return;
        }
        if (visitedNodes.contains(nodeId)) {
            if (pathAncestors.contains(nodeId)) {
                // 真环：回访当前路径上的节点
                markCycle(nodeId, nodesInCycle, nodes);
            }
            // 否则是菱形汇合（跨分支共享），边已由调用方添加，静默返回
            return;
        }

        visitedNodes.add(nodeId);

        // 获取节点信息：Method 或跨层节点（ApiClient / EntryPoint / Component），不认识则停
        Optional<MethodNode> methodOpt = neo4jMethodNodeRepository.findByNodeId(nodeId);
        if (methodOpt.isPresent()) {
            nodes.add(graphNodeOf(methodOpt.get(), currentDepth, incomingCallType, xs));
        } else if (!addCrossLayerNode(nodeId, currentDepth, incomingCallType, xs, nodes)) {
            return;
        }

        // 获取调用关系：CALLS + 跨服务时的 CALLS_REMOTE + 跨层（CALLS_BACKEND / ENTRY_TO_METHOD / INVOKES）
        List<GraphLink> links = outgoingLinks(nodeId, xs);

        pathAncestors.add(nodeId);
        try {
            for (GraphLink link : links) {
                if (edges.size() >= CHAIN_GRAPH_MAX_EDGES) {
                    budget.truncated = true;
                    break;
                }
                // 回边（callee 在当前路径上）即环边，前端渲染为虚线
                boolean isCycleEdge = pathAncestors.contains(link.otherId());
                edges.add(edgeOf(link, nodeId, link.otherId(), isCycleEdge));

                // 递归处理被调用方
                buildDownstreamGraph(link.otherId(), xs, currentDepth + 1, maxDepth,
                    visitedNodes, nodes, edges, nodesInCycle, cycles, link.callType(), pathAncestors, budget);
            }
        } finally {
            pathAncestors.remove(nodeId);
        }
    }

    private static void markCycle(String nodeId, Set<String> nodesInCycle, List<GraphNode> nodes) {
        nodesInCycle.add(nodeId);
        nodes.stream()
            .filter(n -> nodeId.equals(n.getId()))
            .findFirst()
            .ifPresent(n -> n.setInCycle(true));
    }

    /**
     * 递归构建上游调用图（反向遍历 CALLS 边）
     * 镜像 buildDownstreamGraph，方向相反：从 nodeId 向上追溯调用者。
     *
     * <p>跨服务：别的微服务隔着 Feign / Dubbo / HTTP / MQ 调进来的调用方也会被追溯到，并继续沿调用方的 CALLS 往上
     * 到它的入口——「改了提供方的一个方法，哪些服务的哪些接口受影响」就是这条路径。
     * 环的判定与下游一致（当前递归路径上重访才是真环）。
     */
    private void buildUpstreamGraph(String nodeId, XsContext xs, int currentDepth, int maxDepth,
                                    Set<String> visitedNodes, List<GraphNode> nodes, List<GraphEdge> edges,
                                    Set<String> nodesInCycle, String incomingCallType, Set<String> pathAncestors,
                                    ChainBudget budget) {
        if (budget.truncated) {
            return;
        }
        if (nodes.size() >= CHAIN_GRAPH_MAX_NODES || edges.size() >= CHAIN_GRAPH_MAX_EDGES) {
            budget.truncated = true;
            log.warn("[KG ChainGraph] 图已达预算上限（nodes={} edges={}），截断剩余展开", nodes.size(), edges.size());
            return;
        }
        if (currentDepth > maxDepth) {
            return;
        }
        if (visitedNodes.contains(nodeId)) {
            if (pathAncestors.contains(nodeId)) {
                markCycle(nodeId, nodesInCycle, nodes);
            }
            return;
        }

        visitedNodes.add(nodeId);

        // 获取节点信息：Method 或跨层节点（ApiClient / EntryPoint / Component），不认识则停
        Optional<MethodNode> methodOpt = neo4jMethodNodeRepository.findByNodeId(nodeId);
        if (methodOpt.isPresent()) {
            nodes.add(graphNodeOf(methodOpt.get(), -currentDepth, incomingCallType, xs));
        } else if (!addCrossLayerNode(nodeId, -currentDepth, incomingCallType, xs, nodes)) {
            return;
        }

        // 向上追溯：谁调用了当前节点（CALLS + 跨服务时的 CALLS_REMOTE + 跨层（CALLS_BACKEND / INVOKES））
        List<GraphLink> links = incomingLinks(nodeId, xs);

        pathAncestors.add(nodeId);
        try {
            for (GraphLink link : links) {
                if (edges.size() >= CHAIN_GRAPH_MAX_EDGES) {
                    budget.truncated = true;
                    break;
                }
                // 边方向仍然保持 caller → callee（正向）
                boolean isCycleEdge = pathAncestors.contains(link.otherId());
                edges.add(edgeOf(link, link.otherId(), nodeId, isCycleEdge));

                // 递归向上
                buildUpstreamGraph(link.otherId(), xs, currentDepth + 1, maxDepth,
                    visitedNodes, nodes, edges, nodesInCycle, link.callType(), pathAncestors, budget);
            }
        } finally {
            pathAncestors.remove(nodeId);
        }
    }

    // ============================================================
    // 跨服务调用链的遍历上下文
    // ============================================================

    /** 一次遍历的跨服务上下文：是否跟跨服务弱依赖边，以及 projectPath → 微服务名。 */
    private record XsContext(boolean crossService, Map<String, String> serviceByProject) {
        static final XsContext OFF = new XsContext(false, Map.of());

        String serviceOf(String projectPath) {
            return projectPath == null ? null : serviceByProject.get(projectPath);
        }
    }

    /** 遍历用的一条边：项目内 CALLS 与跨服务 CALLS_REMOTE 统一成一个形状（方向由调用方决定）。 */
    private record GraphLink(String otherId, String callType, Integer callLine, String bridgeType,
                             String targetService, String confidence, String evidence, boolean remote) {
    }

    private XsContext xsContext(boolean crossService) {
        if (!crossService) {
            return XsContext.OFF;
        }
        Map<String, String> services = new HashMap<>();
        for (Map<String, Object> row : crossServiceFactReader.serviceNames()) {
            services.put(String.valueOf(row.get("projectPath")), String.valueOf(row.get("serviceName")));
        }
        return new XsContext(true, services);
    }

    /** 某方法的全部出边。 */
    private List<GraphLink> outgoingLinks(String nodeId, XsContext xs) {
        List<GraphLink> links = new ArrayList<>();
        // dispatch 边（IMPL_DISPATCH / FEIGN_BRIDGE）已在 KG 生成阶段物化为 CALLS 边，
        // 所以 findCalleesWithRelation 直接返回所有项目内下游关系，无需 IMPLEMENTS fallback。
        for (Neo4jMethodNodeRepository.CalleeWithRelation r : neo4jMethodNodeRepository.findCalleesWithRelation(nodeId)) {
            links.add(new GraphLink(r.calleeId(), r.callType(), r.callLine(), r.bridgeType(), r.targetService(), null, null, false));
        }
        if (xs.crossService()) {
            for (Map<String, Object> row : crossServiceFactReader.remoteCallees(nodeId)) {
                links.add(remoteLink(row));
            }
        }
        // 跨层（前后端）出边：
        // 前端调用点 → 后端入口（CALLS_BACKEND，含 UNRESOLVED 占位入口）
        for (Neo4jApiClientNodeRepository.BackendEntryRow row : neo4jApiClientNodeRepository.findBackendEntriesCalledByClient(nodeId)) {
            links.add(new GraphLink(row.entryId(), "CALLS_BACKEND", null, "CALLS_BACKEND", null,
                    row.confidence(), null, false));
        }
        // 后端入口 → 入口方法（ENTRY_TO_METHOD）；HTTP 入口的 entryId 常等于方法 nodeId，跳过自环
        neo4jEntryPointNodeRepository.findByEntryId(nodeId)
                .filter(e -> e.getMethodNodeId() != null && !e.getMethodNodeId().equals(nodeId))
                .ifPresent(e -> links.add(new GraphLink(e.getMethodNodeId(), "ENTRY_TO_METHOD", null, null,
                        null, null, null, false)));
        // 前端组件 → 前端调用点（INVOKES）
        for (Neo4jApiClientNodeRepository.ApiClientRow row : neo4jApiClientNodeRepository.findApiClientsInvokedByComponent(nodeId)) {
            links.add(new GraphLink(row.id(), "INVOKES", null, "INVOKES", null, null, null, false));
        }
        return links;
    }

    /** 某节点的全部入边。 */
    private List<GraphLink> incomingLinks(String nodeId, XsContext xs) {
        List<GraphLink> links = new ArrayList<>();
        for (Neo4jMethodNodeRepository.CallerWithRelation r : neo4jMethodNodeRepository.findCallersWithRelation(nodeId)) {
            links.add(new GraphLink(r.callerId(), r.callType(), r.callLine(), r.bridgeType(), r.targetService(), null, null, false));
        }
        if (xs.crossService()) {
            for (Map<String, Object> row : crossServiceFactReader.remoteCallers(nodeId)) {
                links.add(remoteLink(row));
            }
        }
        // 跨层（前后端）入边：
        // 后端方法 ← 它的 HTTP 入口 ← 前端调用点（CALLS_BACKEND）
        for (Neo4jApiClientNodeRepository.ApiClientCallerRow row : neo4jApiClientNodeRepository.findApiClientsCallingEntryMethod(nodeId)) {
            links.add(new GraphLink(row.id(), "CALLS_BACKEND", null, "CALLS_BACKEND", null,
                    row.confidence(), null, false));
        }
        // 后端入口 ← 前端调用点（起点/当前节点就是入口时）
        for (Neo4jApiClientNodeRepository.FrontendCallerRow row : neo4jApiClientNodeRepository.findFrontendCallersByEntryIds(List.of(nodeId))) {
            links.add(new GraphLink(row.apiClientId(), "CALLS_BACKEND", null, "CALLS_BACKEND", null,
                    row.confidence(), null, false));
        }
        // 前端调用点 ← 前端组件（INVOKES）
        for (ComponentNode c : neo4jComponentNodeRepository.findComponentsInvokingClient(nodeId)) {
            links.add(new GraphLink(c.getComponentId(), "INVOKES", null, "INVOKES", null, null, null, false));
        }
        return links;
    }

    private static GraphLink remoteLink(Map<String, Object> row) {
        return new GraphLink(str(row.get("otherId")), str(row.get("protocol")), intOf(row.get("callLine")), "REMOTE",
            str(row.get("targetService")), str(row.get("confidence")), str(row.get("evidence")), true);
    }

    private static GraphNode graphNodeOf(MethodNode method, int depth, String incomingCallType, XsContext xs) {
        // language = external：跨服务目标没解析出来时的占位节点。它没有项目，projectPath 属性上存的是调用方写的目标服务名
        boolean external = "external".equals(method.getLanguage());
        String targetService = external ? method.getProjectPath() : null;
        return GraphNode.builder()
            .id(method.getNodeId())
            .name(method.getMethodName())
            .className(method.getClassName())
            .depth(depth)
            .inCycle(false)
            .callType(incomingCallType)
            .signature(method.getSignature())
            .filePath(method.getFilePath())
            .startLine(method.getStartLine())
            .description(method.getDescription())
            .projectPath(external ? null : method.getProjectPath())
            .serviceName(external ? ("external".equals(targetService) ? null : targetService) : xs.serviceOf(method.getProjectPath()))
            .language(method.getLanguage())
            .nodeType(external ? "ExternalService" : null)
            .build();
    }

    /** 非方法节点（ApiClient / EntryPoint / Component）入图；不认识返回 false，遍历停止。 */
    private boolean addCrossLayerNode(String nodeId, int depth, String incomingCallType, XsContext xs, List<GraphNode> nodes) {
        // ApiClient：前端调用点（url / 源文件 / 组件归属）
        Optional<ApiClientNode> client = neo4jApiClientNodeRepository.findById(nodeId);
        if (client.isPresent()) {
            ApiClientNode a = client.get();
            nodes.add(GraphNode.builder()
                .id(a.getApiClientId())
                .name(a.getUrl())
                .className(a.getSourceFile())
                .depth(depth)
                .inCycle(false)
                .callType(incomingCallType)
                .projectPath(a.getProjectPath())
                .language(a.getLanguage())
                .nodeType("ApiClient")
                .build());
            return true;
        }
        // EntryPoint：后端入口（下游可继续到入口方法）
        Optional<EntryPointNode> entry = neo4jEntryPointNodeRepository.findByEntryId(nodeId);
        if (entry.isPresent()) {
            EntryPointNode e = entry.get();
            nodes.add(GraphNode.builder()
                .id(e.getEntryId())
                .name(e.getEntryKey())
                .className(e.getEntryType())
                .depth(depth)
                .inCycle(false)
                .callType(incomingCallType)
                .projectPath(e.getProjectPath())
                .serviceName(e.getMicroService() != null ? e.getMicroService() : e.getServiceName())
                .language(e.getLanguage())
                .nodeType("EntryPoint")
                .build());
            return true;
        }
        // Component：前端组件/页面（上游终点）
        Optional<ComponentNode> component = neo4jComponentNodeRepository.findById(nodeId);
        if (component.isPresent()) {
            ComponentNode c = component.get();
            nodes.add(GraphNode.builder()
                .id(c.getComponentId())
                .name(c.getComponentName())
                .className(c.getFilePath())
                .depth(depth)
                .inCycle(false)
                .callType(incomingCallType)
                .projectPath(c.getProjectPath())
                .language(c.getLanguage())
                .nodeType("Component")
                .build());
            return true;
        }
        return false;
    }

    private static GraphEdge edgeOf(GraphLink link, String source, String target, boolean isCycleEdge) {        return GraphEdge.builder()
            .source(source)
            .target(target)
            .callType(link.callType())
            .callLine(link.callLine())
            .isCycleEdge(isCycleEdge)
            .bridgeType(link.bridgeType())
            .remote(link.remote())
            .targetService(link.targetService())
            .confidence(link.confidence())
            .evidence(link.evidence())
            .build();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Integer intOf(Object o) {
        return o instanceof Number n ? n.intValue() : null;
    }

    /**
     * 从方法节点ID构建GraphNode
     */
    private GraphNode buildGraphNodeFromMethod(String nodeId, int depth, String projectPath) {
        Optional<MethodNode> methodOpt = neo4jMethodNodeRepository.findByNodeId(nodeId);
        if (methodOpt.isEmpty()) {
            return null;
        }

        MethodNode method = methodOpt.get();
        return GraphNode.builder()
            .id(nodeId)
            .name(method.getMethodName())
            .className(method.getClassName())
            .depth(depth)
            .inCycle(false)
            .signature(method.getSignature())
            .filePath(method.getFilePath())
            .startLine(method.getStartLine())
            .description(method.getDescription())
            .build();
    }

    /**
     * 从缓存构建GraphNode（高性能版本）
     * 避免对每个节点单独查询Neo4j
     */
    private GraphNode buildGraphNodeFromCache(String nodeId, int depth, Map<String, MethodNode> methodMap) {
        MethodNode method = methodMap.get(nodeId);
        if (method == null) {
            return null;
        }

        return GraphNode.builder()
            .id(nodeId)
            .name(method.getMethodName())
            .className(method.getClassName())
            .depth(depth)
            .inCycle(false)
            .signature(method.getSignature())
            .filePath(method.getFilePath())
            .startLine(method.getStartLine())
            .description(method.getDescription())
            .build();
    }

    /**
     * 在图中检测环
     */
    private void detectCyclesInGraph(List<GraphNode> nodes, List<GraphEdge> edges,
                                     List<CallCycleInfo> cycles, Set<String> nodesInCycle) {
        // 构建邻接表
        Map<String, List<String>> adjList = new HashMap<>();
        for (GraphNode node : nodes) {
            adjList.putIfAbsent(node.getId(), new ArrayList<>());
        }
        for (GraphEdge edge : edges) {
            adjList.computeIfAbsent(edge.getSource(), k -> new ArrayList<>()).add(edge.getTarget());
        }

        // 使用DFS检测环
        Set<String> visited = new HashSet<>();
        Set<String> recursionStack = new HashSet<>();
        List<String> currentPath = new ArrayList<>();

        for (GraphNode node : nodes) {
            if (!visited.contains(node.getId())) {
                dfsDetectCycle(node.getId(), adjList, visited, recursionStack, currentPath, cycles, nodesInCycle);
            }
        }
    }

    /**
     * DFS检测环
     */
    private void dfsDetectCycle(String node, Map<String, List<String>> adjList,
                                Set<String> visited, Set<String> recursionStack,
                                List<String> currentPath, List<CallCycleInfo> cycles,
                                Set<String> nodesInCycle) {
        visited.add(node);
        recursionStack.add(node);
        currentPath.add(node);

        List<String> neighbors = adjList.getOrDefault(node, Collections.emptyList());
        for (String neighbor : neighbors) {
            if (recursionStack.contains(neighbor)) {
                // 发现环
                int cycleStartIndex = currentPath.indexOf(neighbor);
                List<String> cyclePath = new ArrayList<>(currentPath.subList(cycleStartIndex, currentPath.size()));
                cyclePath.add(neighbor); // 闭合环

                CallCycleInfo cycleInfo = CallCycleInfo.builder()
                    .cycleId("cycle_" + System.nanoTime())
                    .cyclePath(cyclePath)
                    .startNodeId(neighbor)
                    .cycleLength(cyclePath.size())
                    .build();
                cycles.add(cycleInfo);

                // 标记环中节点
                nodesInCycle.addAll(cyclePath);
            } else if (!visited.contains(neighbor)) {
                dfsDetectCycle(neighbor, adjList, visited, recursionStack, currentPath, cycles, nodesInCycle);
            }
        }

        currentPath.remove(currentPath.size() - 1);
        recursionStack.remove(node);
    }

    /**
     * 从 Neo4j 调用关系中检测环
     */
    private void detectCyclesFromNeo4jRelations(List<Neo4jMethodNodeRepository.CallRelationWithNodes> relations,
                                                List<CallCycleInfo> cycles, Set<String> affectedMethods) {
        // 构建邻接表
        Map<String, List<String>> adjList = new HashMap<>();
        for (Neo4jMethodNodeRepository.CallRelationWithNodes relation : relations) {
            adjList.computeIfAbsent(relation.callerId(), k -> new ArrayList<>())
                .add(relation.calleeId());
        }

        // 使用DFS检测环
        Set<String> visited = new HashSet<>();
        Set<String> recursionStack = new HashSet<>();
        List<String> currentPath = new ArrayList<>();

        for (String node : adjList.keySet()) {
            if (!visited.contains(node)) {
                dfsDetectCycle(node, adjList, visited, recursionStack, currentPath, cycles, affectedMethods);
            }
        }
    }

    /**
     * 查询类实现的所有接口
     */
    public ApiResponse<List<String>> getInterfaces(
            String className,
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<String> interfaces;
        try (Session neoSession = neo4jDriver.session(neo4jSessionConfig)) {
            interfaces = neoSession.run(
                "MATCH (c)-[:IMPLEMENTS]->(i) WHERE c.name = $className AND c.projectPath IN $paths RETURN DISTINCT i.name AS name",
                Map.of("className", className, "paths", paths)
            ).list(record -> record.get("name").asString());
        }
        return ApiResponse.success(interfaces);
    }

    /**
     * 模糊搜索方法（按类名或方法名）
     */
    @GetMapping("/method/search")
    public ApiResponse<List<Map<String, Object>>> searchMethods(
            @RequestParam String keyword,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(defaultValue = "50") int limit) {

        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<MethodNode> byMethod = neo4jMethodNodeRepository
                .findByProjectPathsAndMethodNameContaining(paths, keyword);
        List<MethodNode> byClass = neo4jMethodNodeRepository
                .findByProjectPathsAndClassNameContaining(paths, keyword);

        Set<String> seen = new HashSet<>();
        List<Map<String, Object>> results = new ArrayList<>();
        for (MethodNode node : byMethod) {
            if (seen.add(node.getNodeId()) && results.size() < limit) {
                results.add(toMethodSummary(node));
            }
        }
        for (MethodNode node : byClass) {
            if (seen.add(node.getNodeId()) && results.size() < limit) {
                results.add(toMethodSummary(node));
            }
        }
        return ApiResponse.success(results);
    }

    private Map<String, Object> toMethodSummary(MethodNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("nodeId", node.getNodeId());
        map.put("className", node.getClassName());
        map.put("methodName", node.getMethodName());
        map.put("signature", node.getSignature());
        map.put("filePath", node.getFilePath());
        map.put("description", node.getDescription());
        map.put("serviceName", node.getServiceName());
        map.put("language", node.getLanguage());
        map.put("framework", node.getFramework());
        return map;
    }

    /**
     * 查询方法详情（包含方法体）
     */
    @GetMapping("/method/detail")
    public ApiResponse<Map<String, Object>> getMethodDetail(
            @RequestParam String nodeId,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {

        return neo4jMethodNodeRepository.findByNodeId(nodeId)
            .map(node -> {
                Map<String, Object> result = new HashMap<>();
                result.put("nodeId", node.getNodeId());
                result.put("className", node.getClassName());
                result.put("methodName", node.getMethodName());
                result.put("signature", node.getSignature());
                result.put("filePath", node.getFilePath());
                result.put("startLine", node.getStartLine());
                result.put("endLine", node.getEndLine());
                result.put("complexity", node.getComplexity());
                result.put("thrownExceptions", node.getThrownExceptions());
                result.put("caughtExceptions", node.getCaughtExceptions());
                result.put("methodBody", node.getMethodBody());
                result.put("projectPath", node.getProjectPath());
                result.put("description", node.getDescription());
                result.put("serviceName", node.getServiceName());
                result.put("language", node.getLanguage());
                result.put("framework", node.getFramework());
                return ApiResponse.success(result);
            })
            .orElse(ApiResponse.error(404, "未找到方法: " + nodeId));
    }

    /**
     * 按类名查询所有方法
     */
    @GetMapping("/method/by-class")
    public ApiResponse<List<Map<String, Object>>> getMethodsByClass(
            @RequestParam String className,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {

        List<String> paths = scopePaths(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        List<Map<String, Object>> results = new ArrayList<>();
        List<MethodNode> nodes = neo4jMethodNodeRepository.findByProjectPathsAndClassName(paths, className);
        for (MethodNode node : nodes) {
            Map<String, Object> map = new HashMap<>();
            map.put("nodeId", node.getNodeId());
            map.put("className", node.getClassName());
            map.put("methodName", node.getMethodName());
            map.put("signature", node.getSignature());
            map.put("startLine", node.getStartLine());
            map.put("endLine", node.getEndLine());
            map.put("filePath", node.getFilePath());
            map.put("complexity", node.getComplexity());
            map.put("description", node.getDescription());
            map.put("serviceName", node.getServiceName());
            map.put("language", node.getLanguage());
            map.put("framework", node.getFramework());
            results.add(map);
        }
        return ApiResponse.success(results);
    }

    // ============================================================
    // MyBatis 相关 API
    // ============================================================

    /**
     * 获取 Mapper 列表
     * GET /api/knowledge-graph/mybatis/mappers
     * 重构版：从 Neo4j 查询
     */
    public ApiResponse<List<String>> getMyBatisMappers(
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        try {
            List<String> mapperInterfaces = neo4jSqlNodeRepository.findDistinctMapperInterfacesByProjectPaths(paths);
            return ApiResponse.success(mapperInterfaces);
        } catch (Exception e) {
            log.error("[MyBatis Mappers] Failed to get mappers", e);
            throw new RuntimeException("查询 Mapper 列表失败: " + e.getMessage(), e);
        }
    }

    /**
     * 获取 SQL 语句列表
     * GET /api/knowledge-graph/mybatis/sql
     * 重构版：从 Neo4j 查询
     */
    public ApiResponse<List<SqlNode>> getMyBatisSqlList(
            String projectPath,
            List<String> projectPaths,
            String mapperInterface,
            String statementType) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        try {
            List<SqlNode> sqlNodes;
            if (mapperInterface != null && !mapperInterface.isEmpty()) {
                sqlNodes = neo4jSqlNodeRepository.findByMapperInterfaceAndProjectPaths(paths, mapperInterface);
            } else if (statementType != null && !statementType.isEmpty()) {
                sqlNodes = neo4jSqlNodeRepository.findByStatementTypeAndProjectPaths(paths, statementType);
            } else {
                sqlNodes = neo4jSqlNodeRepository.findByProjectPaths(paths);
            }
            return ApiResponse.success(sqlNodes);
        } catch (Exception e) {
            log.error("[MyBatis SQL] Failed to get SQL list", e);
            throw new RuntimeException("查询 SQL 列表失败: " + e.getMessage(), e);
        }
    }

    // ============================================================
    // 桥接关系查询 API
    // ============================================================

    /**
     * 获取方法的所有桥接关系
     * GET /api/knowledge-graph/call-chain/{nodeId}/bridges
     * 查询指定方法涉及的所有桥接调用（Mapper/MQ/Feign/HTTP等）
     */
    public ApiResponse<List<BridgeRelation>> getMethodBridges(
            String nodeId,
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        String resolvedPath = paths.isEmpty() ? "" : paths.get(0);

        log.info("[KG Bridges] Query bridges for nodeId: {}, projectPath: {}", nodeId, resolvedPath);

        // 查找方法节点 - 使用 Neo4j
        Optional<MethodNode> methodOpt = neo4jMethodNodeRepository.findByNodeId(nodeId);
        if (methodOpt.isEmpty()) {
            return ApiResponse.error(404, "未找到方法节点: " + nodeId);
        }

        MethodNode method = methodOpt.get();
        List<BridgeRelation> bridges = new ArrayList<>();

        // 获取该方法作为调用方的所有调用关系 - 使用 Neo4j
        List<Neo4jMethodNodeRepository.CalleeWithRelation> outgoingCalls = neo4jMethodNodeRepository.findCalleesWithRelation(nodeId);

        for (Neo4jMethodNodeRepository.CalleeWithRelation relation : outgoingCalls) {
            // 只处理桥接类型的调用
            if (relation.bridgeType() != null && !"DIRECT".equals(relation.bridgeType())) {
                BridgeRelation bridge = buildBridgeRelationFromNeo4j(relation, method, resolvedPath);
                bridges.add(bridge);
            }
        }

        log.info("[KG Bridges] Found {} bridges for nodeId: {}", bridges.size(), nodeId);
        return ApiResponse.success(bridges);
    }

    /**
     * 获取 Mapper 的 SQL 信息
     * GET /api/knowledge-graph/mapper/{mapperInterface}/sql
     * 查询指定 Mapper 接口的所有 SQL 语句
     */
    public ApiResponse<List<SqlNode>> getMapperSql(
            String mapperInterface,
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        String resolvedPath = paths.get(0);

        log.info("[KG Mapper SQL] Query SQL for mapper: {}, projectPath: {}", mapperInterface, resolvedPath);

        try {
            // URL 解码 mapperInterface（可能包含包路径）
            String decodedMapperInterface = java.net.URLDecoder.decode(mapperInterface, "UTF-8");

            List<SqlNode> sqlNodes = neo4jSqlNodeRepository.findByMapperInterfaceAndProjectPath(
                    decodedMapperInterface, resolvedPath);

            log.info("[KG Mapper SQL] Found {} SQL statements for mapper: {}", sqlNodes.size(), decodedMapperInterface);
            return ApiResponse.success(sqlNodes);
        } catch (Exception e) {
            log.error("[KG Mapper SQL] Failed to query SQL for mapper: {}", mapperInterface, e);
            throw new RuntimeException("查询 Mapper SQL 失败: " + e.getMessage(), e);
        }
    }

    /**
     * 获取 FeignClient 完整调用链
     * GET /api/knowledge-graph/feign/{serviceName}/call-chain
     * 从 Feign bridge 两端分别展开：上游追溯到入口点，下游追溯到叶子节点
     * 返回完整的 CallChainGraphResponse（可直接用 ChainChart 渲染）
     */
    public ApiResponse<CallChainGraphResponse> getFeignCallChain(
            String serviceName,
            String projectPath,
            List<String> projectPaths,
            int maxDepth) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        String resolvedPath = paths.get(0);

        log.info("[KG Feign] Query full call chain for service: {}", serviceName);

        try {
            String decodedServiceName = java.net.URLDecoder.decode(serviceName, "UTF-8");

            // 1. 找到所有 FEIGN bridge 边
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> feignCalls =
                neo4jMethodNodeRepository.findByBridgeTypeAndProjectPaths(paths, "FEIGN");

            // 按 serviceName 过滤
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> matchedBridges = feignCalls.stream()
                .filter(call -> decodedServiceName.equals(call.targetService()))
                .collect(Collectors.toList());

            if (matchedBridges.isEmpty()) {
                log.info("[KG Feign] No Feign bridges found for service: {}", decodedServiceName);
                return ApiResponse.success(CallChainGraphResponse.builder()
                    .entryId("")
                    .entryType("FEIGN_CLIENT")
                    .entryKey(decodedServiceName)
                    .maxDepth(0)
                    .totalNodes(0)
                    .nodes(new ArrayList<>())
                    .edges(new ArrayList<>())
                    .cycles(new ArrayList<>())
                    .cycleCount(0)
                    .nodesInCycle(new HashSet<>())
                    .build());
            }

            // 2. 合并所有 bridge 的上游 + 下游图
            List<GraphNode> allNodes = new ArrayList<>();
            List<GraphEdge> allEdges = new ArrayList<>();
            Set<String> globalVisited = new HashSet<>();
            Set<String> nodesInCycle = new HashSet<>();
            List<CallCycleInfo> cycles = new ArrayList<>();
            ChainBudget budget = new ChainBudget();

            for (Neo4jMethodNodeRepository.CallRelationWithNodes bridge : matchedBridges) {
                // 上游：从 FeignClient 方法向上追溯
                buildUpstreamGraph(bridge.callerId(), XsContext.OFF, 0, maxDepth,
                    globalVisited, allNodes, allEdges, nodesInCycle, null, new HashSet<>(), budget);

                // 下游：从 ServiceImpl 方法向下追溯
                buildDownstreamGraph(bridge.calleeId(), XsContext.OFF, 0, maxDepth,
                    globalVisited, allNodes, allEdges, nodesInCycle, cycles, null, new HashSet<>(), budget);

                // 确保 bridge 边本身存在
                boolean bridgeEdgeExists = allEdges.stream()
                    .anyMatch(e -> e.getSource().equals(bridge.callerId()) && e.getTarget().equals(bridge.calleeId()));
                if (!bridgeEdgeExists) {
                    allEdges.add(GraphEdge.builder()
                        .source(bridge.callerId())
                        .target(bridge.calleeId())
                        .callType(bridge.callType())
                        .callLine(bridge.callLine() != null ? bridge.callLine() : 0)
                        .isCycleEdge(false)
                        .build());
                }
            }

            // 3. 重新标准化深度（找到最小深度作为偏移量，让所有深度 >= 0）
            int minDepth = allNodes.stream()
                .mapToInt(n -> n.getDepth() != null ? n.getDepth() : 0)
                .min().orElse(0);
            if (minDepth < 0) {
                for (GraphNode node : allNodes) {
                    node.setDepth((node.getDepth() != null ? node.getDepth() : 0) - minDepth);
                }
            }

            int actualMaxDepth = allNodes.stream()
                .mapToInt(n -> n.getDepth() != null ? n.getDepth() : 0)
                .max().orElse(0);

            CallChainGraphResponse response = CallChainGraphResponse.builder()
                .entryId(matchedBridges.get(0).callerId())
                .entryType("FEIGN_CLIENT")
                .entryKey(decodedServiceName)
                .maxDepth(actualMaxDepth)
                .totalNodes(allNodes.size())
                .nodes(allNodes)
                .edges(allEdges)
                .cycles(cycles)
                .cycleCount(cycles.size())
                .nodesInCycle(nodesInCycle)
                .truncated(budget.truncated)
                .build();

            log.info("[KG Feign] Full chain for service {}: {} nodes, {} edges, {} bridges",
                decodedServiceName, allNodes.size(), allEdges.size(), matchedBridges.size());

            return ApiResponse.success(response);
        } catch (Exception e) {
            log.error("[KG Feign] Failed to query call chain for service: {}", serviceName, e);
            return ApiResponse.error(500, "查询失败: " + e.getMessage());
        }
    }

    /**
     * 获取 MQ 完整调用链
     * GET /api/knowledge-graph/mq/{topic}/call-chain
     * 从 MQ bridge 两端分别展开：上游追溯到入口点，下游追溯到叶子节点
     * 返回完整的 CallChainGraphResponse
     */
    public ApiResponse<CallChainGraphResponse> getMQCallChain(
            String topic,
            String projectPath,
            List<String> projectPaths,
            int maxDepth) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }
        String resolvedPath = paths.get(0);

        log.info("[KG MQ] Query full call chain for topic: {}", topic);

        try {
            String decodedTopic = java.net.URLDecoder.decode(topic, "UTF-8");

            // 1. 找到所有 MQ bridge 边
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> mqCalls =
                neo4jMethodNodeRepository.findByBridgeTypeAndProjectPaths(paths, "MQ");

            // 按 topic 过滤
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> matchedBridges = mqCalls.stream()
                .filter(call -> decodedTopic.equals(call.targetEndpoint()))
                .collect(Collectors.toList());

            if (matchedBridges.isEmpty()) {
                log.info("[KG MQ] No MQ bridges found for topic: {}", decodedTopic);
                return ApiResponse.success(CallChainGraphResponse.builder()
                    .entryId("")
                    .entryType("MQ_LISTENER")
                    .entryKey(decodedTopic)
                    .maxDepth(0)
                    .totalNodes(0)
                    .nodes(new ArrayList<>())
                    .edges(new ArrayList<>())
                    .cycles(new ArrayList<>())
                    .cycleCount(0)
                    .nodesInCycle(new HashSet<>())
                    .build());
            }

            // 2. 合并所有 bridge 的上游 + 下游图
            List<GraphNode> allNodes = new ArrayList<>();
            List<GraphEdge> allEdges = new ArrayList<>();
            Set<String> globalVisited = new HashSet<>();
            Set<String> nodesInCycle = new HashSet<>();
            List<CallCycleInfo> cycles = new ArrayList<>();
            ChainBudget budget = new ChainBudget();

            for (Neo4jMethodNodeRepository.CallRelationWithNodes bridge : matchedBridges) {
                // 上游：从 Producer 方法向上追溯
                buildUpstreamGraph(bridge.callerId(), XsContext.OFF, 0, maxDepth,
                    globalVisited, allNodes, allEdges, nodesInCycle, null, new HashSet<>(), budget);

                // 下游：从 Consumer 方法向下追溯
                buildDownstreamGraph(bridge.calleeId(), XsContext.OFF, 0, maxDepth,
                    globalVisited, allNodes, allEdges, nodesInCycle, cycles, null, new HashSet<>(), budget);

                // 确保 bridge 边本身存在
                boolean bridgeEdgeExists = allEdges.stream()
                    .anyMatch(e -> e.getSource().equals(bridge.callerId()) && e.getTarget().equals(bridge.calleeId()));
                if (!bridgeEdgeExists) {
                    allEdges.add(GraphEdge.builder()
                        .source(bridge.callerId())
                        .target(bridge.calleeId())
                        .callType(bridge.callType())
                        .callLine(bridge.callLine() != null ? bridge.callLine() : 0)
                        .isCycleEdge(false)
                        .build());
                }
            }

            // 3. 标准化深度
            int minDepth = allNodes.stream()
                .mapToInt(n -> n.getDepth() != null ? n.getDepth() : 0)
                .min().orElse(0);
            if (minDepth < 0) {
                for (GraphNode node : allNodes) {
                    node.setDepth((node.getDepth() != null ? node.getDepth() : 0) - minDepth);
                }
            }

            int actualMaxDepth = allNodes.stream()
                .mapToInt(n -> n.getDepth() != null ? n.getDepth() : 0)
                .max().orElse(0);

            CallChainGraphResponse response = CallChainGraphResponse.builder()
                .entryId(matchedBridges.get(0).callerId())
                .entryType("MQ_LISTENER")
                .entryKey(decodedTopic)
                .maxDepth(actualMaxDepth)
                .totalNodes(allNodes.size())
                .nodes(allNodes)
                .edges(allEdges)
                .cycles(cycles)
                .cycleCount(cycles.size())
                .nodesInCycle(nodesInCycle)
                .truncated(budget.truncated)
                .build();

            log.info("[KG MQ] Full chain for topic {}: {} nodes, {} edges, {} bridges",
                decodedTopic, allNodes.size(), allEdges.size(), matchedBridges.size());

            return ApiResponse.success(response);
        } catch (Exception e) {
            log.error("[KG MQ] Failed to query call chain for topic: {}", topic, e);
            return ApiResponse.error(500, "查询失败: " + e.getMessage());
        }
    }

    /**
     * 获取桥接统计信息
     * GET /api/knowledge-graph/bridge-stats
     * 获取项目中各类桥接关系的统计信息
     */
    @GetMapping("/bridge-stats")
    public ApiResponse<BridgeStats> getBridgeStats(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        log.info("[KG Bridge Stats] Query bridge stats for projects: {}", paths);

        try {
            // 获取各类统计数据 - 使用 Neo4j 批量查询
            int totalCallRelations = (int) neo4jMethodNodeRepository.countCallRelationsByProjectPaths(paths);
            int mapperCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "MAPPER");
            int feignCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "FEIGN");
            int httpCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "HTTP");
            int mqCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "MQ");
            int jpaCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "JPA");
            int aspectCallCount = (int) neo4jMethodNodeRepository.countByBridgeTypeAndProjectPaths(paths, "ASPECT");

            long myBatisSqlCount = neo4jSqlNodeRepository.countByProjectPaths(paths);
            int myBatisMapperCount = (int) neo4jSqlNodeRepository.countDistinctMapperInterfacesByProjectPaths(paths);

            // 计算总桥接数（非 DIRECT 调用）
            int totalBridges = mapperCallCount + feignCallCount + httpCallCount + mqCallCount + jpaCallCount + aspectCallCount;

            // 跳转率计算方式变更：基于有 targetService/targetEndpoint 的调用
            int jumpableCount = feignCallCount + mqCallCount + httpCallCount;
            double jumpableRate = totalBridges > 0 ? (double) jumpableCount / totalBridges : 0.0;

            // 构建各类型统计
            Map<String, Integer> bridgeTypeCounts = new java.util.HashMap<>();
            bridgeTypeCounts.put("MAPPER", mapperCallCount);
            bridgeTypeCounts.put("FEIGN", feignCallCount);
            bridgeTypeCounts.put("HTTP", httpCallCount);
            bridgeTypeCounts.put("MQ", mqCallCount);
            bridgeTypeCounts.put("JPA", jpaCallCount);
            bridgeTypeCounts.put("ASPECT", aspectCallCount);

            // 统计外部服务调用 - 使用 Neo4j 批量查询
            Map<String, Integer> externalServiceCalls = new java.util.HashMap<>();
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> feignCalls = neo4jMethodNodeRepository.findByBridgeTypeAndProjectPaths(paths, "FEIGN");
            for (Neo4jMethodNodeRepository.CallRelationWithNodes call : feignCalls) {
                if (call.targetService() != null) {
                    externalServiceCalls.merge(call.targetService(), 1, Integer::sum);
                }
            }

            // 统计 MQ Topic 调用 - 使用 Neo4j 批量查询
            Map<String, Integer> mqTopicCalls = new java.util.HashMap<>();
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> mqCalls = neo4jMethodNodeRepository.findByBridgeTypeAndProjectPaths(paths, "MQ");
            for (Neo4jMethodNodeRepository.CallRelationWithNodes call : mqCalls) {
                if (call.targetEndpoint() != null) {
                    mqTopicCalls.merge(call.targetEndpoint(), 1, Integer::sum);
                }
            }

            BridgeStats stats = BridgeStats.builder()
                    .projectPath(String.join(",", paths))
                    .totalCallRelations(totalCallRelations)
                    .totalBridges(totalBridges)
                    .bridgeTypeCounts(bridgeTypeCounts)
                    .mapperCallCount(mapperCallCount)
                    .feignCallCount(feignCallCount)
                    .httpCallCount(httpCallCount)
                    .mqCallCount(mqCallCount)
                    .jpaCallCount(jpaCallCount)
                    .aspectCallCount(aspectCallCount)
                    .myBatisSqlCount((int) myBatisSqlCount)
                    .myBatisMapperCount(myBatisMapperCount)
                    .jumpableRate(jumpableRate)
                    .externalServiceCalls(externalServiceCalls)
                    .mqTopicCalls(mqTopicCalls)
                    .build();

            log.info("[KG Bridge Stats] Stats calculated: totalBridges={}, mapper={}, feign={}, mq={}",
                    totalBridges, mapperCallCount, feignCallCount, mqCallCount);

            return ApiResponse.success(stats);
        } catch (Exception e) {
            log.error("[KG Bridge Stats] Failed to calculate bridge stats for projects: {}", paths, e);
            return ApiResponse.error(500, "查询失败: " + e.getMessage());
        }
    }

    /**
     * 按类型查询桥接关系列表
     * GET /api/knowledge-graph/bridges/by-type
     */
    @GetMapping("/bridges/by-type")
    public ApiResponse<List<Map<String, Object>>> getBridgesByType(
            @RequestParam String bridgeType,
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) {
            return ApiResponse.error(400, "projectPath or projectPaths required");
        }

        log.info("[KG Bridges] Query bridges by type: {} for projects: {}", bridgeType, paths);

        try {
            List<Neo4jMethodNodeRepository.CallRelationWithNodes> calls =
                    neo4jMethodNodeRepository.findByBridgeTypeAndProjectPaths(paths, bridgeType);

            List<Map<String, Object>> result = new ArrayList<>();
            for (Neo4jMethodNodeRepository.CallRelationWithNodes call : calls) {
                Map<String, Object> row = new java.util.HashMap<>();
                row.put("callerClassName", call.callerClassName());
                row.put("callerMethodName", call.callerMethodName());
                row.put("calleeClassName", call.calleeClassName());
                row.put("calleeMethodName", call.calleeMethodName());
                row.put("bridgeType", call.bridgeType());
                row.put("callLine", call.callLine());
                row.put("targetService", call.targetService());
                row.put("targetEndpoint", call.targetEndpoint());
                row.put("sqlId", call.sqlId());
                result.add(row);
            }

            log.info("[KG Bridges] Found {} bridges of type: {}", result.size(), bridgeType);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("[KG Bridges] Failed to query bridges by type: {}", bridgeType, e);
            return ApiResponse.error(500, "查询桥接关系失败: " + e.getMessage());
        }
    }

    /**
     * 构建桥接关系对象
     */
    /**
     * 从 Neo4j 关系数据构建 BridgeRelation
     */
    private BridgeRelation buildBridgeRelationFromNeo4j(Neo4jMethodNodeRepository.CalleeWithRelation relation,
                                                         MethodNode sourceMethod, String projectPath) {
        BridgeRelation.BridgeRelationBuilder builder = BridgeRelation.builder()
                .sourceNodeId(sourceMethod.getNodeId())
                .sourceClassName(sourceMethod.getClassName())
                .sourceMethodName(sourceMethod.getMethodName())
                .bridgeType(relation.bridgeType())
                .callLine(relation.callLine());

        List<BridgeRelation.BridgeTargetDetail> targetDetails = new ArrayList<>();

        // 获取被调用方法信息
        neo4jMethodNodeRepository.findByNodeId(relation.calleeId()).ifPresent(callee -> {
            BridgeRelation.BridgeTargetDetail detail = BridgeRelation.BridgeTargetDetail.builder()
                    .targetType("METHOD")
                    .targetNodeId(callee.getNodeId())
                    .targetClassName(callee.getClassName())
                    .targetMethodName(callee.getMethodName())
                    .build();
            targetDetails.add(detail);
        });

        builder.targetDetails(targetDetails);
        builder.jumpable(!targetDetails.isEmpty());

        return builder.build();
    }

    /**
     * 规范化路径格式（将反斜杠转换为正斜杠）
     * 确保与 Neo4j 中存储的路径格式一致
     */
    private String normalizePath(String path) {
        return com.huawei.hisi.utils.PathUtils.normalize(path);
    }

    /** Driver 遍历得到的节点；跨服务时 projectPath / language 用来标注节点属于哪个微服务。 */
    private record ChainNode(String nodeId, String className, String methodName, String signature,
                             String filePath, Integer startLine, Integer depth, String description,
                             String projectPath, String language) {
    }

    /** Driver 遍历得到的边；remote = 跨服务弱依赖边（CALLS_REMOTE），带置信度与目标服务。 */
    private record ChainEdge(String sourceId, String targetId, String callType, Integer callLine,
                             boolean remote, String confidence, String targetService) {
    }

    private record ChainTraversal(List<ChainNode> nodes, List<ChainEdge> edges) {
    }

    /**
     * 使用 Neo4j Driver 从入口做一次变长遍历，拿到调用链的全部节点与边。
     * 注意：变长路径不支持参数绑定，必须使用字符串拼接。
     * 使用 min(length(path)) 对每个节点只保留最小深度，避免重复。
     *
     * <p>跨服务时关系类型是 CALLS 与 CALLS_REMOTE 的并集：被调到的别的微服务的方法出现在同一条链路里，
     * 节点带所属项目，弱依赖边带 confidence / targetService。
     */
    private ChainTraversal traverseCallChain(String entryKey, List<String> projectPaths, int maxDepth, boolean crossService) {
        String relTypes = crossService ? "CALLS|CALLS_REMOTE" : "CALLS";
        List<ChainNode> nodes = new ArrayList<>();
        List<ChainEdge> edges = new ArrayList<>();
        Map<String, Object> params = Map.of(
            "entryKey", entryKey,
            "projectPaths", projectPaths
        );

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            // 使用聚合查询，每个 nodeId 只返回一次（取最小深度）
            String nodeQuery = """
                MATCH (ep:EntryPoint)
                WHERE ep.entryKey = $entryKey AND ep.projectPath IN $projectPaths
                WITH ep.methodNodeId as entryMethodId
                MATCH (entry:Method {nodeId: entryMethodId})
                MATCH path = (entry)-[:%s*0..%d]->(m:Method)
                WITH m, min(length(path)) as depth
                RETURN m.nodeId as nodeId, m.className as className,
                       m.methodName as methodName, m.signature as signature,
                       m.filePath as filePath, m.startLine as startLine,
                       m.description as description, depth,
                       m.projectPath as projectPath, m.language as language
                ORDER BY depth, nodeId
                """.formatted(relTypes, maxDepth);
            var nodeResult = session.run(nodeQuery, params);
            while (nodeResult.hasNext()) {
                Record record = nodeResult.next();
                nodes.add(new ChainNode(
                    record.get("nodeId").asString(""),
                    record.get("className").asString(""),
                    record.get("methodName").asString(""),
                    record.get("signature").asString(""),
                    record.get("filePath").asString(""),
                    record.get("startLine").asInt(0),
                    record.get("depth").asInt(0),
                    record.get("description").isNull() ? null : record.get("description").asString(),
                    record.get("projectPath").isNull() ? null : record.get("projectPath").asString(),
                    record.get("language").isNull() ? null : record.get("language").asString()
                ));
            }

            String edgeQuery = """
                MATCH (ep:EntryPoint)
                WHERE ep.entryKey = $entryKey AND ep.projectPath IN $projectPaths
                WITH ep.methodNodeId as entryMethodId
                MATCH (entry:Method {nodeId: entryMethodId})
                MATCH path = (entry)-[:%s*1..%d]->(method:Method)
                UNWIND relationships(path) as r
                RETURN DISTINCT startNode(r).nodeId as sourceId,
                       endNode(r).nodeId as targetId,
                       coalesce(r.callType, r.protocol) as callType, r.callLine as callLine,
                       type(r) = 'CALLS_REMOTE' as remote,
                       r.confidence as confidence, r.targetService as targetService
                """.formatted(relTypes, maxDepth);
            var edgeResult = session.run(edgeQuery, params);
            while (edgeResult.hasNext()) {
                Record record = edgeResult.next();
                edges.add(new ChainEdge(
                    record.get("sourceId").asString(""),
                    record.get("targetId").asString(""),
                    record.get("callType").isNull() ? null : record.get("callType").asString(),
                    record.get("callLine").isNull() ? null : record.get("callLine").asInt(0),
                    record.get("remote").isTrue(),
                    record.get("confidence").isNull() ? null : record.get("confidence").asString(),
                    record.get("targetService").isNull() ? null : record.get("targetService").asString()
                ));
            }
        }

        return new ChainTraversal(nodes, edges);
    }

    /**
     * 从 Neo4j 图遍历结果构建调用链视图
     * 返回格式兼容前端 CallChainView 接口
     */
    private Map<String, Object> buildChainViewFromNeo4j(ChainTraversal traversal, String entryKey, XsContext xs) {
        List<ChainNode> nodes = traversal.nodes();
        List<ChainEdge> edges = traversal.edges();

        Map<String, Object> result = new HashMap<>();
        result.put("entryKey", entryKey);
        result.put("crossService", xs.crossService());
        // 入口所属项目 = 深度 0 的那个节点所属的项目（原来把多个 projectPath 拼成一个串当项目路径，入口信息查不到）
        String entryProject = nodes.stream()
            .filter(n -> n.depth() == 0 && n.projectPath() != null)
            .map(ChainNode::projectPath)
            .findFirst()
            .orElse(null);
        result.put("projectPath", entryProject);

        // 构建 nodeId -> node 映射
        Map<String, ChainNode> nodeMap = new HashMap<>();
        for (ChainNode node : nodes) {
            nodeMap.put(node.nodeId(), node);
        }

        // 构建邻接表：caller -> list of callees
        Map<String, List<String>> adjacencyList = new HashMap<>();
        Map<String, String> callerMap = new HashMap<>();

        for (ChainEdge edge : edges) {
            adjacencyList.computeIfAbsent(edge.sourceId(), k -> new ArrayList<>()).add(edge.targetId());
        }

        // 从入口点开始 BFS 计算正确的深度
        // 入口点是深度0的节点（nodes中depth=0的那个）
        String entryNodeId = null;
        for (ChainNode node : nodes) {
            if (node.depth() == 0) {
                entryNodeId = node.nodeId();
                break;
            }
        }

        // 使用 BFS 重新计算深度和 callerId
        Map<String, Integer> correctDepth = new HashMap<>();
        if (entryNodeId != null) {
            java.util.Queue<String> queue = new java.util.LinkedList<>();
            queue.offer(entryNodeId);
            correctDepth.put(entryNodeId, 0);

            while (!queue.isEmpty()) {
                String current = queue.poll();
                int currentDepth = correctDepth.get(current);

                List<String> callees = adjacencyList.get(current);
                if (callees != null) {
                    for (String callee : callees) {
                        if (!correctDepth.containsKey(callee)) {
                            correctDepth.put(callee, currentDepth + 1);
                            callerMap.put(callee, current);
                            queue.offer(callee);
                        }
                    }
                }
            }
        }

        // 统计每个深度的节点数量
        Map<Integer, Integer> depthDistribution = new HashMap<>();
        for (Integer d : correctDepth.values()) {
            depthDistribution.merge(d, 1, Integer::sum);
        }
        log.info("[KG Build] BFS depths calculated: entryNodeId={}, total nodes={}, depth distribution={}",
            entryNodeId, correctDepth.size(), depthDistribution);

        // 查询入口点信息
        if (entryProject != null) {
            List<EntryPointNode> entryPoints = neo4jEntryPointNodeRepository
                .findByProjectPathsAndEntryKey(List.of(entryProject), entryKey);
            if (!entryPoints.isEmpty()) {
                EntryPointNode ep = entryPoints.get(0);
                result.put("entryId", ep.getEntryId());
                result.put("entryType", ep.getEntryType());
                result.put("entryService", xs.serviceOf(entryProject));
            } else {
                result.put("entryId", entryKey.hashCode() + "");
                result.put("entryType", "HTTP");
            }
        } else {
            result.put("entryId", entryKey.hashCode() + "");
            result.put("entryType", "HTTP");
        }

        // 按深度分组构建 chain（使用 BFS 计算的正确深度）
        Map<Integer, List<Map<String, Object>>> chain = new HashMap<>();
        int maxDepth = 0;
        int reachableNodes = 0;

        for (ChainNode node : nodes) {
            // 使用 BFS 计算的深度，如果没有则跳过（不可达节点）
            Integer depth = correctDepth.get(node.nodeId());
            if (depth == null) {
                continue; // 跳过不可达节点
            }
            reachableNodes++;
            maxDepth = Math.max(maxDepth, depth);

            Map<String, Object> nodeData = new HashMap<>();
            nodeData.put("nodeId", node.nodeId());
            nodeData.put("className", node.className());
            nodeData.put("methodName", node.methodName());
            nodeData.put("signature", node.signature());
            nodeData.put("filePath", node.filePath());
            nodeData.put("startLine", node.startLine());
            nodeData.put("endLine", node.startLine()); // 没有 endLine，用 startLine 代替
            nodeData.put("depth", depth);
            nodeData.put("description", node.description());
            nodeData.put("callerId", callerMap.get(node.nodeId()));
            nodeData.put("callPath", new ArrayList<String>()); // 简化处理
            nodeData.put("complexity", 1); // 默认值
            nodeData.put("methodBody", ""); // 简化处理
            nodeData.put("thrownExceptions", new ArrayList<String>()); // 简化处理
            putService(nodeData, node, xs);

            chain.computeIfAbsent(depth, k -> new ArrayList<>()).add(nodeData);
        }

        log.info("[KG Build] Reachable nodes: {}/{}", reachableNodes, nodes.size());
        log.info("[KG Build] Final maxDepth={}, totalNodes={}", maxDepth, reachableNodes);

        result.put("chain", chain);
        result.put("maxDepth", maxDepth);
        result.put("totalNodes", reachableNodes);

        // 同时保留 nodes 和 edges 用于图展示（也使用正确深度）
        List<Map<String, Object>> nodeList = new ArrayList<>();
        for (ChainNode node : nodes) {
            Integer depth = correctDepth.get(node.nodeId());
            if (depth == null) {
                continue; // 跳过不可达节点
            }
            Map<String, Object> nodeData = new HashMap<>();
            nodeData.put("nodeId", node.nodeId());
            nodeData.put("className", node.className());
            nodeData.put("methodName", node.methodName());
            nodeData.put("signature", node.signature());
            nodeData.put("filePath", node.filePath());
            nodeData.put("startLine", node.startLine());
            nodeData.put("depth", depth);
            nodeData.put("description", node.description());
            putService(nodeData, node, xs);
            nodeList.add(nodeData);
        }
        result.put("nodes", nodeList);

        // 只保留可达节点之间的边
        List<Map<String, Object>> edgeList = new ArrayList<>();
        for (ChainEdge edge : edges) {
            // 只添加两端都在可达节点中的边
            if (correctDepth.containsKey(edge.sourceId()) && correctDepth.containsKey(edge.targetId())) {
                Map<String, Object> edgeMap = new HashMap<>();
                edgeMap.put("source", edge.sourceId());
                edgeMap.put("target", edge.targetId());
                edgeMap.put("callType", edge.callType());
                edgeMap.put("callLine", edge.callLine());
                if (edge.remote()) {
                    edgeMap.put("remote", true);
                    edgeMap.put("bridgeType", "REMOTE");
                    edgeMap.put("confidence", edge.confidence());
                    edgeMap.put("targetService", edge.targetService());
                }
                edgeList.add(edgeMap);
            }
        }
        result.put("edges", edgeList);
        result.put("totalEdges", edgeList.size());
        result.put("remoteEdgeCount", edgeList.stream().filter(e -> Boolean.TRUE.equals(e.get("remote"))).count());
        result.put("services", nodeList.stream()
            .map(n -> n.get("serviceName"))
            .filter(Objects::nonNull)
            .distinct()
            .collect(Collectors.toList()));

        return result;
    }

    /** 链路节点带上所属项目与微服务（跨服务时前端据此分组/打服务徽标；占位节点只有目标服务名）。 */
    private static void putService(Map<String, Object> nodeData, ChainNode node, XsContext xs) {
        boolean external = "external".equals(node.language());
        nodeData.put("projectPath", external ? null : node.projectPath());
        nodeData.put("serviceName", external
            ? ("external".equals(node.projectPath()) ? null : node.projectPath())
            : xs.serviceOf(node.projectPath()));
        if (external) {
            nodeData.put("nodeType", "ExternalService");
        }
    }

    // ==================== 聚合视图端点（multi-perspective-platform Phase 2） ====================

    @GetMapping("/dashboard")
    public ApiResponse<Map<String, Object>> getDashboard(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String language) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");
        paths = expandBindingScope(paths);

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            // 领域列表：读 DomainNode（技术耦合 + LLM 业务语义检测结果，非包名切片）
            var domainRecs = session.run(
                "MATCH (d:DomainNode) WHERE d.projectPath IN $paths\n" +
                "RETURN d.domainId AS domainId, d.domainName AS domainName,\n" +
                "       d.confidence AS confidence, d.methodCount AS methodCount,\n" +
                "       d.classCount AS classCount\n" +
                "ORDER BY d.methodCount DESC",
                Map.of("paths", paths));

            List<Map<String, Object>> domains = new ArrayList<>();
            while (domainRecs.hasNext()) {
                var r = domainRecs.next();
                Map<String, Object> d = new HashMap<>();
                d.put("domainId", r.get("domainId").asString());
                d.put("name", r.get("domainName").asString("未命名"));
                d.put("confidence", r.get("confidence").asDouble(0.0));
                d.put("methodCount", r.get("methodCount").asInt(0));
                d.put("classCount", r.get("classCount").asInt(0));
                domains.add(d);
            }

            // 领域间依赖：读 INTERACTS_WITH 关系（领域粒度）
            var depRecs = session.run(
                "MATCH (d1:DomainNode)-[x:INTERACTS_WITH]->(d2:DomainNode)\n" +
                "WHERE d1.projectPath IN $paths\n" +
                "RETURN d1.domainId AS source, d2.domainId AS target, coalesce(x.weight, 0) AS weight",
                Map.of("paths", paths));

            List<Map<String, Object>> interactions = new ArrayList<>();
            while (depRecs.hasNext()) {
                var r = depRecs.next();
                Map<String, Object> dep = new HashMap<>();
                dep.put("source", r.get("source").asString());
                dep.put("target", r.get("target").asString());
                dep.put("weight", r.get("weight").asInt(0));
                interactions.add(dep);
            }

            // 循环依赖检测：双向 interactions
            Map<String, String> domainNameMap = new HashMap<>();
            for (Map<String, Object> dom : domains) {
                domainNameMap.put((String) dom.get("domainId"), (String) dom.get("name"));
            }
            Set<String> reported = new HashSet<>();
            List<Map<String, Object>> risks = new ArrayList<>();
            int cyclicDependencyCount = 0;
            for (Map<String, Object> dep : interactions) {
                String src = (String) dep.get("source");
                String tgt = (String) dep.get("target");
                boolean reverse = interactions.stream().anyMatch(d ->
                    d.get("source").equals(tgt) && d.get("target").equals(src));
                if (reverse && !reported.contains(src + "↔" + tgt) && !reported.contains(tgt + "↔" + src)) {
                    reported.add(src + "↔" + tgt);
                    Map<String, Object> risk = new HashMap<>();
                    risk.put("severity", "HIGH");
                    risk.put("type", "cyclic");
                    risk.put("source", src);
                    risk.put("target", tgt);
                    risk.put("message", domainNameMap.getOrDefault(src, src) + " ↔ "
                        + domainNameMap.getOrDefault(tgt, tgt) + " 存在循环依赖");
                    risks.add(risk);
                    cyclicDependencyCount++;
                }
            }

            // 文件级热点 Top 5（ChurnNode.riskScore + 文件最大复杂度 + layerRole）
            var hotRecs = session.run(
                "MATCH (c:ChurnNode) WHERE c.projectPath IN $paths AND c.riskScore IS NOT NULL\n" +
                "OPTIONAL MATCH (m:Method {projectPath: c.projectPath}) WHERE m.filePath = c.filePath\n" +
                "WITH c, max(coalesce(m.complexity, 0)) AS maxComplexity,\n" +
                "     split(toLower(coalesce(collect(DISTINCT m.packageName)[0], '')), '.')[-1] AS last\n" +
                "RETURN c.filePath AS filePath, coalesce(c.commitCount90d, 0) AS commitCount90d,\n" +
                "       c.riskScore AS riskScore, maxComplexity AS complexity,\n" +
                "       CASE WHEN last = 'controller' OR last = 'handler' THEN 'CONTROLLER'\n" +
                "            WHEN last = 'service' THEN 'SERVICE'\n" +
                "            WHEN last = 'repository' OR last = 'dao' OR last = 'mapper' THEN 'REPOSITORY'\n" +
                "            WHEN last = 'dto' OR last = 'model' OR last = 'entity' THEN 'MODEL'\n" +
                "            WHEN last = 'util' OR last = 'config' THEN 'UTILITY'\n" +
                "            ELSE 'UNKNOWN' END AS layerRole\n" +
                "ORDER BY c.riskScore DESC LIMIT 5",
                Map.of("paths", paths));

            List<Map<String, Object>> hotspots = new ArrayList<>();
            while (hotRecs.hasNext()) {
                var r = hotRecs.next();
                Map<String, Object> h = new HashMap<>();
                h.put("filePath", r.get("filePath").asString(""));
                h.put("commitCount90d", r.get("commitCount90d").asInt(0));
                h.put("riskScore", r.get("riskScore").asDouble(0));
                h.put("complexity", r.get("complexity").asInt(0));
                h.put("layerRole", r.get("layerRole").asString("UNKNOWN"));
                hotspots.add(h);
            }

            // 分层违规检测：读 ModuleNode.layerRole + DEPENDS_ON 边，用分层规则引擎判定违规
            int layeredViolationsCount = 0;
            try {
                Map<String, String> moduleLayers = new HashMap<>();
                List<String[]> depends = new ArrayList<>();
                var layerRecs = session.run(
                    "MATCH (m:ModuleNode) WHERE m.projectPath IN $paths\n" +
                    "RETURN m.moduleName AS name, m.layerRole AS layerRole",
                    Map.of("paths", paths));
                while (layerRecs.hasNext()) {
                    var r = layerRecs.next();
                    moduleLayers.put(r.get("name").asString(), r.get("layerRole").asString("UNKNOWN"));
                }
                var depRecs2 = session.run(
                    "MATCH (m1:ModuleNode)-[d:DEPENDS_ON]->(m2:ModuleNode)\n" +
                    "WHERE m1.projectPath IN $paths\n" +
                    "RETURN m1.moduleName AS src, m2.moduleName AS tgt",
                    Map.of("paths", paths));
                while (depRecs2.hasNext()) {
                    var r = depRecs2.next();
                    depends.add(new String[]{ r.get("src").asString(), r.get("tgt").asString() });
                }
                List<LayeredRuleEngine.Violation> violations = layeredRuleEngine.detect(moduleLayers, depends);
                layeredViolationsCount = violations.size();
                for (LayeredRuleEngine.Violation v : violations) {
                    Map<String, Object> risk = new HashMap<>();
                    risk.put("severity", "MEDIUM");
                    risk.put("type", "layered");
                    risk.put("source", v.sourceModule());
                    risk.put("target", v.targetModule());
                    risk.put("message", v.reason());
                    risks.add(risk);
                }
            } catch (Exception e) {
                log.warn("[Dashboard] 分层违规检测失败: {}", e.getMessage());
            }

            Map<String, Object> kpis = new HashMap<>();
            // KPI 与真实图库对齐（2026-12-17 大项目复测）：v7 图谱不生成 DomainNode，原来全读它 → 恒 0 与明细矛盾。
            // 方法总数/领域数直接数节点；循环依赖数用包级+模块级环的真实检测结果。
            long realTotalMethods = 0;
            long realTotalDomains = 0;
            try {
                var methodCountRec = session.run(
                        "MATCH (m:Method) WHERE m.projectPath IN $paths RETURN count(m) AS c",
                        Map.of("paths", paths));
                if (methodCountRec.hasNext()) {
                    realTotalMethods = methodCountRec.next().get("c").asLong();
                }
                var roleRec = session.run(
                        "MATCH (c:Class) WHERE c.projectPath IN $paths AND c.classRole IS NOT NULL "
                                + "RETURN count(DISTINCT c.classRole) AS c",
                        Map.of("paths", paths));
                if (roleRec.hasNext()) {
                    realTotalDomains = roleRec.next().get("c").asLong();
                }
            } catch (Exception e) {
                log.warn("[Dashboard] KPI 计数查询失败: {}", e.getMessage());
            }
            long realCycleCount = 0;
            ApiResponse<Map<String, Object>> pkgCycles = getPackageCycles(null, paths);
            if (pkgCycles.isSuccess() && pkgCycles.getData() != null) {
                realCycleCount += ((java.util.List<?>) pkgCycles.getData().getOrDefault("cycles", List.of())).size();
            }
            ApiResponse<Map<String, Object>> modCycles = getModuleCycles(null, paths);
            if (modCycles.isSuccess() && modCycles.getData() != null) {
                realCycleCount += ((java.util.List<?>) modCycles.getData().getOrDefault("cycles", List.of())).size();
            }
            kpis.put("totalMethods", realTotalMethods);
            kpis.put("totalDomains", realTotalDomains);
            kpis.put("cyclicDependencies", realCycleCount);
            kpis.put("layeredViolations", layeredViolationsCount);
            kpis.put("avgCoupling", interactions.isEmpty() ? 0.0
                : Math.round(interactions.stream().mapToInt(d -> (int) d.get("weight")).average().orElse(0) * 10.0) / 10.0);

            Map<String, Object> result = new HashMap<>();
            result.put("domains", domains);
            result.put("interactions", interactions);
            result.put("kpis", kpis);
            result.put("risks", risks);
            result.put("hotspots", hotspots);
            return ApiResponse.success(result);
        }
    }

    /**
     * 范围展开：对每个路径调用 {@link FrontendBackendFactReader#connectedProjectPaths}（经 CALLS_BACKEND 相连的项目），
     * 展开后去重合并。没有跨层边时退化为原路径集合。
     */
    private List<String> expandBindingScope(List<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        List<String> expanded = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String p : paths) {
            if (seen.add(p)) {
                expanded.add(p);
            }
            for (String resolved : frontendBackendFactReader.connectedProjectPaths(List.of(p))) {
                if (seen.add(resolved)) {
                    expanded.add(resolved);
                }
            }
        }
        return expanded;
    }

    /**
     * 查询两个模块（包）之间的方法级依赖子图。
     * 用于架构仪表盘"分层违规"下钻：sourceModule → targetModule 的直接调用关系。
     */
    public ApiResponse<Map<String, Object>> getModuleDependencyGraph(
            String projectPath,
            List<String> projectPaths,
            String sourceModule,
            String targetModule) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");
        if (sourceModule == null || sourceModule.isBlank()
            || targetModule == null || targetModule.isBlank()) {
            return ApiResponse.error(400, "sourceModule and targetModule required");
        }

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var recs = session.run(
                "MATCH (caller:Method)-[r:CALLS]->(callee:Method)\n" +
                "WHERE caller.projectPath IN $paths AND callee.projectPath IN $paths\n" +
                "  AND caller.packageName = $sourceModule AND callee.packageName = $targetModule\n" +
                "RETURN caller.nodeId AS srcId, caller.methodName AS srcName, caller.className AS srcClass,\n" +
                "       caller.signature AS srcSignature, caller.filePath AS srcFile, caller.startLine AS srcLine,\n" +
                "       callee.nodeId AS tgtId, callee.methodName AS tgtName, callee.className AS tgtClass,\n" +
                "       callee.signature AS tgtSignature, callee.filePath AS tgtFile, callee.startLine AS tgtLine,\n" +
                "       r.callType AS callType, r.callLine AS callLine\n" +
                "ORDER BY srcClass, tgtClass",
                Map.of("paths", paths, "sourceModule", sourceModule, "targetModule", targetModule));

            return ApiResponse.success(collectGraphResult(recs));
        }
    }

    /**
     * 查询两个领域之间的方法级依赖子图（双向）。
     * 用于架构仪表盘"循环依赖"下钻：复用三层结构 Domain-[:BELONGS_TO]->Class-[:HAS_METHOD]->Method。
     */
    public ApiResponse<Map<String, Object>> getDomainDependencyGraph(
            String projectPath,
            List<String> projectPaths,
            String sourceDomain,
            String targetDomain) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");
        if (sourceDomain == null || sourceDomain.isBlank()
            || targetDomain == null || targetDomain.isBlank()) {
            return ApiResponse.error(400, "sourceDomain and targetDomain required");
        }

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var recs = session.run(
                "MATCH (a:Method)-[r:CALLS]->(b:Method)\n" +
                "WHERE a.projectPath IN $paths AND b.projectPath IN $paths\n" +
                "MATCH (da:DomainNode)-[:BELONGS_TO]->(:Class)-[:HAS_METHOD]->(a)\n" +
                "MATCH (db:DomainNode)-[:BELONGS_TO]->(:Class)-[:HAS_METHOD]->(b)\n" +
                "WHERE da.domainId IN [$sourceDomain, $targetDomain]\n" +
                "  AND db.domainId IN [$sourceDomain, $targetDomain]\n" +
                "  AND da.domainId <> db.domainId\n" +
                "RETURN a.nodeId AS srcId, a.methodName AS srcName, a.className AS srcClass,\n" +
                "       a.signature AS srcSignature, a.filePath AS srcFile, a.startLine AS srcLine,\n" +
                "       b.nodeId AS tgtId, b.methodName AS tgtName, b.className AS tgtClass,\n" +
                "       b.signature AS tgtSignature, b.filePath AS tgtFile, b.startLine AS tgtLine,\n" +
                "       r.callType AS callType, r.callLine AS callLine\n" +
                "ORDER BY srcClass, tgtClass",
                Map.of("paths", paths, "sourceDomain", sourceDomain, "targetDomain", targetDomain));
            return ApiResponse.success(collectGraphResult(recs));
        }
    }

    /** 将 src/tgt 列查询结果收集为 {nodes, edges} 图结构（边去重）。 */
    private Map<String, Object> collectGraphResult(Result recs) {
        Map<String, GraphNode> nodeMap = new LinkedHashMap<>();
        Set<String> edgeKeys = new LinkedHashSet<>();
        List<GraphEdge> edges = new ArrayList<>();
        while (recs.hasNext()) {
            var r = recs.next();
            String srcId = r.get("srcId").asString();
            String tgtId = r.get("tgtId").asString();

            nodeMap.computeIfAbsent(srcId, k -> GraphNode.builder()
                .id(srcId)
                .name(r.get("srcName").asString(""))
                .className(r.get("srcClass").asString(""))
                .depth(0)
                .inCycle(false)
                .callType("DIRECT")
                .signature(r.get("srcSignature").isNull() ? null : r.get("srcSignature").asString())
                .filePath(r.get("srcFile").isNull() ? null : r.get("srcFile").asString())
                .startLine(r.get("srcLine").isNull() ? null : r.get("srcLine").asInt())
                .build());
            nodeMap.computeIfAbsent(tgtId, k -> GraphNode.builder()
                .id(tgtId)
                .name(r.get("tgtName").asString(""))
                .className(r.get("tgtClass").asString(""))
                .depth(1)
                .inCycle(false)
                .callType("DIRECT")
                .signature(r.get("tgtSignature").isNull() ? null : r.get("tgtSignature").asString())
                .filePath(r.get("tgtFile").isNull() ? null : r.get("tgtFile").asString())
                .startLine(r.get("tgtLine").isNull() ? null : r.get("tgtLine").asInt())
                .build());

            String edgeKey = srcId + "->" + tgtId;
            if (edgeKeys.add(edgeKey)) {
                edges.add(GraphEdge.builder()
                    .source(srcId)
                    .target(tgtId)
                    .callType(r.get("callType").asString("DIRECT"))
                    .callLine(r.get("callLine").isNull() ? null : r.get("callLine").asInt())
                    .isCycleEdge(false)
                    .build());
            }
        }
        Map<String, Object> result = new HashMap<>();
        result.put("nodes", new ArrayList<>(nodeMap.values()));
        result.put("edges", edges);
        return result;
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getBuildModules(
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<ModuleNode> modules = moduleNodeRepository.findBuildModulesByProjectPaths(paths);
        var graph = buildModuleGraphAssembler.assemble(modules);

        List<Map<String, Object>> nodes = modules.stream().map(m -> {
            Map<String, Object> n = new HashMap<>();
            n.put("moduleName", m.getModuleName());
            n.put("groupId", m.getGroupId());
            n.put("artifactId", m.getArtifactId());
            n.put("version", m.getVersion());
            n.put("projectPath", m.getProjectPath());
            return n;
        }).collect(Collectors.toList());

        List<Map<String, Object>> edges = graph.edges().stream().map(e -> {
            Map<String, Object> ed = new HashMap<>();
            ed.put("source", e.source());
            ed.put("target", e.target());
            return ed;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        return ApiResponse.success(result);
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getBuildModuleCycles(
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<ModuleNode> modules = moduleNodeRepository.findBuildModulesByProjectPaths(paths);
        var graph = buildModuleGraphAssembler.assemble(modules);
        List<TarjanSccDetector.Edge> edges = graph.edges().stream()
            .map(e -> new TarjanSccDetector.Edge(e.source(), e.target()))
            .collect(Collectors.toList());
        var clusters = tarjanSccDetector.detect(edges);
        var classified = cycleClassifier.classifyModuleCycles(clusters);

        List<Map<String, Object>> items = classified.stream().map(c -> {
            Map<String, Object> item = new HashMap<>();
            item.put("nodes", c.nodes());
            item.put("level", c.level());
            item.put("message", c.message());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("cycles", items);
        result.put("cycleCount", items.size());
        return ApiResponse.success(result);
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getBuildModuleLayerViolations(
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<ModuleNode> modules = moduleNodeRepository.findBuildModulesByProjectPaths(paths);
        var graph = buildModuleGraphAssembler.assemble(modules);
        List<ModuleLayerRuleEngine.Violation> violations = moduleLayerRuleEngine.detect(graph.edges(), modules);

        List<Map<String, Object>> items = violations.stream().map(v -> {
            Map<String, Object> item = new HashMap<>();
            item.put("source", v.source());
            item.put("target", v.target());
            item.put("type", v.type());
            item.put("sourceLayer", v.sourceLayer());
            item.put("targetLayer", v.targetLayer());
            item.put("message", v.message());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("violations", items);
        return ApiResponse.success(result);
    }

    @GetMapping("/package-dependencies")
    public ApiResponse<Map<String, Object>> getPackageDependencies(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var nodeRecs = session.run(
                "MATCH (m:ModuleNode {level: 'package'}) WHERE m.projectPath IN $paths\n" +
                "RETURN m.moduleName AS name, m.layerRole AS layerRole, coalesce(m.methodCount, 0) AS methodCount",
                Map.of("paths", paths));
            while (nodeRecs.hasNext()) {
                var r = nodeRecs.next();
                Map<String, Object> n = new HashMap<>();
                n.put("moduleName", r.get("name").asString());
                n.put("layerRole", r.get("layerRole").asString("UNKNOWN"));
                n.put("methodCount", r.get("methodCount").asInt(0));
                nodes.add(n);
            }
            var edgeRecs = session.run(
                "MATCH (m1:ModuleNode {level: 'package'})-[d:DEPENDS_ON]->(m2:ModuleNode {level: 'package'})\n" +
                "WHERE m1.projectPath IN $paths\n" +
                "RETURN m1.moduleName AS src, m2.moduleName AS tgt, coalesce(d.weight, 0) AS weight",
                Map.of("paths", paths));
            while (edgeRecs.hasNext()) {
                var r = edgeRecs.next();
                Map<String, Object> e = new HashMap<>();
                e.put("source", r.get("src").asString());
                e.put("target", r.get("tgt").asString());
                e.put("weight", r.get("weight").asInt(0));
                edges.add(e);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        return ApiResponse.success(result);
    }

    @GetMapping("/package-cycles")
    public ApiResponse<Map<String, Object>> getPackageCycles(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        // 读包级 DEPENDS_ON 边 + layerRole
        Map<String, String> layerRoleByModule = new LinkedHashMap<>();
        List<TarjanSccDetector.Edge> edges = new ArrayList<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var layerRecs = session.run(
                "MATCH (m:ModuleNode {level: 'package'}) WHERE m.projectPath IN $paths\n" +
                "RETURN m.moduleName AS name, m.layerRole AS layerRole",
                Map.of("paths", paths));
            while (layerRecs.hasNext()) {
                var r = layerRecs.next();
                layerRoleByModule.put(r.get("name").asString(), r.get("layerRole").asString("UNKNOWN"));
            }
            var edgeRecs = session.run(
                "MATCH (m1:ModuleNode {level: 'package'})-[d:DEPENDS_ON]->(m2:ModuleNode {level: 'package'})\n" +
                "WHERE m1.projectPath IN $paths\n" +
                "RETURN m1.moduleName AS src, m2.moduleName AS tgt",
                Map.of("paths", paths));
            while (edgeRecs.hasNext()) {
                var r = edgeRecs.next();
                edges.add(new TarjanSccDetector.Edge(r.get("src").asString(), r.get("tgt").asString()));
            }
        }

        var clusters = tarjanSccDetector.detect(edges);
        var classified = cycleClassifier.classifyPackageCycles(clusters, layerRoleByModule);

        List<Map<String, Object>> items = classified.stream().map(c -> {
            Map<String, Object> item = new HashMap<>();
            item.put("nodes", c.nodes());
            item.put("level", c.level());
            item.put("message", c.message());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("cycles", items);
        result.put("cycleCount", items.size());
        return ApiResponse.success(result);
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getModuleCycles(
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<ModuleNode> modules = moduleNodeRepository.findBuildModulesByProjectPaths(paths);
        var graph = buildModuleGraphAssembler.assemble(modules);
        List<TarjanSccDetector.Edge> edges = graph.edges().stream()
            .map(e -> new TarjanSccDetector.Edge(e.source(), e.target()))
            .collect(Collectors.toList());
        var clusters = tarjanSccDetector.detect(edges);
        var classified = cycleClassifier.classifyModuleCycles(clusters);

        List<Map<String, Object>> items = classified.stream().map(c -> {
            Map<String, Object> item = new HashMap<>();
            item.put("nodes", c.nodes());
            item.put("level", c.level());
            item.put("message", c.message());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("cycles", items);
        result.put("cycleCount", items.size());
        return ApiResponse.success(result);
    }

    @GetMapping("/class-layer-violations")
    public ApiResponse<Map<String, Object>> getClassLayerViolations(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        // 读所有 ClassNode 的 classRole
        Map<String, String> roleByClass = new LinkedHashMap<>();
        List<ClassNode> classNodes = neo4jClassNodeRepository.findByProjectPathIn(paths);
        for (ClassNode c : classNodes) {
            roleByClass.put(c.getClassName(),
                c.getClassRole() == null ? ClassLayerRoleDetector.UNKNOWN : c.getClassRole());
        }

        // 类级调用依赖：HAS_METHOD -> CALLS -> HAS_METHOD 间接聚合
        List<TarjanSccDetector.Edge> classEdges = new ArrayList<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var recs = session.run(
                "MATCH (c1:Class {projectPath: $path})-[h1:HAS_METHOD]->(m1:Method)-[r:CALLS]->(m2:Method)<-[h2:HAS_METHOD]-(c2:Class)\n" +
                "WHERE c1.projectPath IN $paths AND c2.projectPath IN $paths\n" +
                "  AND c1.className <> c2.className\n" +
                "RETURN DISTINCT c1.className AS src, c2.className AS tgt",
                Map.of("paths", paths, "path", paths.get(0)));
            while (recs.hasNext()) {
                var r = recs.next();
                classEdges.add(new TarjanSccDetector.Edge(r.get("src").asString(), r.get("tgt").asString()));
            }
        }

        var violations = classLayerViolationDetector.detect(classEdges, roleByClass);
        List<Map<String, Object>> items = violations.stream().map(v -> {
            Map<String, Object> item = new HashMap<>();
            item.put("source", v.source());
            item.put("target", v.target());
            item.put("sourceRole", v.sourceRole());
            item.put("targetRole", v.targetRole());
            item.put("message", v.message());
            return item;
        }).collect(Collectors.toList());

        Map<String, Object> result = new HashMap<>();
        result.put("violations", items);
        return ApiResponse.success(result);
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getClassDependencies(
            String projectPath,
            List<String> projectPaths,
            List<String> packages) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            // 类节点（按包过滤，若指定 packages）
            String classCypher = packages == null || packages.isEmpty()
                ? "MATCH (c:Class) WHERE c.projectPath IN $paths RETURN c.className AS name, c.classRole AS role, c.classRoleSource AS roleSource, c.packageName AS pkg"
                : "MATCH (c:Class) WHERE c.projectPath IN $paths AND c.packageName IN $packages RETURN c.className AS name, c.classRole AS role, c.classRoleSource AS roleSource, c.packageName AS pkg";
            var classRecs = session.run(classCypher,
                packages == null || packages.isEmpty()
                    ? Map.of("paths", paths)
                    : Map.of("paths", paths, "packages", packages));
            while (classRecs.hasNext()) {
                var r = classRecs.next();
                Map<String, Object> n = new HashMap<>();
                n.put("className", r.get("name").asString());
                n.put("classRole", r.get("role").asString(ClassLayerRoleDetector.UNKNOWN));
                n.put("classRoleSource", r.get("roleSource").asString("UNKNOWN"));
                n.put("packageName", r.get("pkg").asString(""));
                nodes.add(n);
            }

            // 类级调用依赖（HAS_METHOD -> CALLS -> HAS_METHOD）
            String edgeCypher = packages == null || packages.isEmpty()
                ? "MATCH (c1:Class {projectPath: $path})-[h1:HAS_METHOD]->(m1:Method)-[r:CALLS]->(m2:Method)<-[h2:HAS_METHOD]-(c2:Class)\n" +
                  "WHERE c1.projectPath IN $paths AND c2.projectPath IN $paths AND c1.className <> c2.className\n" +
                  "RETURN DISTINCT c1.className AS src, c2.className AS tgt"
                : "MATCH (c1:Class {projectPath: $path})-[h1:HAS_METHOD]->(m1:Method)-[r:CALLS]->(m2:Method)<-[h2:HAS_METHOD]-(c2:Class)\n" +
                  "WHERE c1.projectPath IN $paths AND c2.projectPath IN $paths AND c1.className <> c2.className\n" +
                  "  AND c1.packageName IN $packages AND c2.packageName IN $packages\n" +
                  "RETURN DISTINCT c1.className AS src, c2.className AS tgt";
            var edgeRecs = session.run(edgeCypher,
                packages == null || packages.isEmpty()
                    ? Map.of("paths", paths, "path", paths.get(0))
                    : Map.of("paths", paths, "path", paths.get(0), "packages", packages));
            while (edgeRecs.hasNext()) {
                var r = edgeRecs.next();
                Map<String, Object> e = new HashMap<>();
                e.put("source", r.get("src").asString());
                e.put("target", r.get("tgt").asString());
                edges.add(e);
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        return ApiResponse.success(result);
    }

    @GetMapping("/class-ego-net")
    public ApiResponse<Map<String, Object>> getClassEgoNet(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) List<String> packages) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");
        if (packages == null || packages.isEmpty()) return ApiResponse.error(400, "packages required");

        // 中心类（中心包内所有类）+ 一跳邻居类（依赖/被依赖），均带所在包
        Map<String, Map<String, Object>> nodeByName = new LinkedHashMap<>();
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        Set<String> centerClasses = new LinkedHashSet<>();

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            // 1. 中心包内所有类
            var centerRecs = session.run(
                "MATCH (c:Class) WHERE c.projectPath IN $paths AND c.packageName IN $packages\n" +
                "RETURN c.className AS name, c.classRole AS role, c.classRoleSource AS roleSource, c.packageName AS pkg\n" +
                "ORDER BY name",
                Map.of("paths", paths, "packages", packages));
            while (centerRecs.hasNext()) {
                var r = centerRecs.next();
                String name = r.get("name").asString();
                centerClasses.add(name);
                Map<String, Object> n = new HashMap<>();
                n.put("className", name);
                n.put("classRole", r.get("role").asString("UNKNOWN"));
                n.put("classRoleSource", r.get("roleSource").asString("UNKNOWN"));
                n.put("packageName", r.get("pkg").asString(""));
                n.put("center", true);
                nodes.add(n);
                nodeByName.put(name, n);
            }

            // 2. 涉及中心类的调用边（中心类 ↔ 中心类 或 中心类 ↔ 邻居类）
            var edgeRecs = session.run(
                "MATCH (c1:Class)-[:HAS_METHOD]->(m1:Method)-[:CALLS]->(m2:Method)<-[:HAS_METHOD]-(c2:Class)\n" +
                "WHERE c1.projectPath IN $paths AND c2.projectPath IN $paths AND c1.className <> c2.className\n" +
                "  AND (c1.packageName IN $packages OR c2.packageName IN $packages)\n" +
                "RETURN DISTINCT c1.className AS src, c2.className AS tgt",
                Map.of("paths", paths, "packages", packages));
            Set<String> neighborClasses = new LinkedHashSet<>();
            while (edgeRecs.hasNext()) {
                var r = edgeRecs.next();
                String src = r.get("src").asString();
                String tgt = r.get("tgt").asString();
                Map<String, Object> e = new HashMap<>();
                e.put("source", src);
                e.put("target", tgt);
                edges.add(e);
                if (!centerClasses.contains(src)) neighborClasses.add(src);
                if (!centerClasses.contains(tgt)) neighborClasses.add(tgt);
            }

            // 3. 邻居类节点（带所在包）
            if (!neighborClasses.isEmpty()) {
                var neighborRecs = session.run(
                    "MATCH (c:Class) WHERE c.projectPath IN $paths AND c.className IN $names\n" +
                    "RETURN c.className AS name, c.classRole AS role, c.classRoleSource AS roleSource, c.packageName AS pkg\n" +
                    "ORDER BY name",
                    Map.of("paths", paths, "names", new ArrayList<>(neighborClasses)));
                while (neighborRecs.hasNext()) {
                    var r = neighborRecs.next();
                    String name = r.get("name").asString();
                    if (nodeByName.containsKey(name)) continue;
                    Map<String, Object> n = new HashMap<>();
                    n.put("className", name);
                    n.put("classRole", r.get("role").asString("UNKNOWN"));
                    n.put("classRoleSource", r.get("roleSource").asString("UNKNOWN"));
                    n.put("packageName", r.get("pkg").asString(""));
                    n.put("center", false);
                    nodes.add(n);
                    nodeByName.put(name, n);
                }
            }
        }

        Map<String, Object> result = new HashMap<>();
        result.put("nodes", nodes);
        result.put("edges", edges);
        return ApiResponse.success(result);
    }

    @GetMapping("/layer-domain-matrix")
    public ApiResponse<Map<String, Object>> getLayerDomainMatrix(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<Map<String, Object>> classes = new ArrayList<>();
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var recs = session.run(
                "MATCH (c:Class) WHERE c.projectPath IN $paths\n" +
                "OPTIONAL MATCH (d:DomainNode)-[:BELONGS_TO]->(c) WHERE d.projectPath IN $paths\n" +
                "RETURN c.className AS className,\n" +
                "       coalesce(c.classRole, 'UNKNOWN') AS classRole,\n" +
                "       coalesce(d.domainName, '未归属') AS domainName\n" +
                "ORDER BY classRole, domainName, className",
                Map.of("paths", paths));
            while (recs.hasNext()) {
                var r = recs.next();
                Map<String, Object> item = new HashMap<>();
                item.put("className", r.get("className").asString());
                item.put("classRole", r.get("classRole").asString("UNKNOWN"));
                item.put("domainName", r.get("domainName").asString("未归属"));
                classes.add(item);
            }
        }
        Map<String, Object> result = new HashMap<>();
        result.put("classes", classes);
        return ApiResponse.success(result);
    }

    @GetMapping("/dsm")
    public ApiResponse<Map<String, Object>> getDsm(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String language,
            @RequestParam(required = false, defaultValue = "package") String level) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var records = session.run(
                "MATCH (mod:ModuleNode) WHERE mod.projectPath IN $paths\n" +
                "OPTIONAL MATCH (mod)-[d:DEPENDS_ON]->(target:ModuleNode)\n" +
                "RETURN mod.moduleName AS name, target.moduleName AS targetName,\n" +
                "       d.weight AS weight, d.bridgeTypes AS bridgeTypes\n" +
                "ORDER BY name, targetName",
                Map.of("paths", paths));

            Map<String, Integer> indexMap = new LinkedHashMap<>();
            List<Map<String, Object>> cells = new ArrayList<>();
            while (records.hasNext()) {
                var r = records.next();
                String src = r.get("name").asString();
                String tgt = r.get("targetName").asString(null);
                indexMap.putIfAbsent(src, indexMap.size());
                if (tgt != null) {
                    indexMap.putIfAbsent(tgt, indexMap.size());
                    Map<String, Object> cell = new HashMap<>();
                    cell.put("sourceIdx", indexMap.get(src));
                    cell.put("targetIdx", indexMap.get(tgt));
                    cell.put("weight", r.get("weight").asInt(0));
                    cells.add(cell);
                }
            }

            List<String> labels = new ArrayList<>(indexMap.keySet());
            Map<String, Object> result = new HashMap<>();
            result.put("modules", labels);
            result.put("cells", cells);
            result.put("level", level);
            return ApiResponse.success(result);
        }
    }

    /**
     * DSM 下钻：勾选若干模块（包），返回这些包内部类之间的依赖矩阵（类粒度）。
     * 通过 ModuleNode -[:CONTAINS]-> Method 边定位包内方法，再按 className 聚合类间 CALLS。
     */
    @GetMapping("/dsm/drill-down")
    public ApiResponse<Map<String, Object>> getDsmDrillDown(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam List<String> modules) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");
        if (modules == null || modules.isEmpty()) return ApiResponse.error(400, "modules required");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var records = session.run(
                "MATCH (m1:Method {projectPath: $projectPath})-[r:CALLS]->(m2:Method {projectPath: $projectPath})\n" +
                "WHERE m1.packageName IN $modules AND m2.packageName IN $modules\n" +
                "  AND m1.className <> m2.className\n" +
                "RETURN m1.className AS src, m2.className AS tgt, count(r) AS weight\n" +
                "ORDER BY src, tgt",
                Map.of("projectPath", paths.get(0), "modules", modules));

            Map<String, Integer> indexMap = new LinkedHashMap<>();
            List<Map<String, Object>> cells = new ArrayList<>();
            while (records.hasNext()) {
                var r = records.next();
                String src = r.get("src").asString();
                String tgt = r.get("tgt").asString();
                indexMap.putIfAbsent(src, indexMap.size());
                indexMap.putIfAbsent(tgt, indexMap.size());
                Map<String, Object> cell = new HashMap<>();
                cell.put("sourceIdx", indexMap.get(src));
                cell.put("targetIdx", indexMap.get(tgt));
                cell.put("weight", r.get("weight").asInt(0));
                cells.add(cell);
            }

            List<String> labels = new ArrayList<>(indexMap.keySet());
            Map<String, Object> result = new HashMap<>();
            result.put("modules", labels);
            result.put("cells", cells);
            result.put("level", "class");
            return ApiResponse.success(result);
        }
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getHotspots(
            String projectPath,
            List<String> projectPaths,
            String language,
            int limit) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var records = session.run(
                "MATCH (c:ChurnNode) WHERE c.projectPath IN $paths AND c.riskScore IS NOT NULL\n" +
                "OPTIONAL MATCH (m:Method {projectPath: c.projectPath}) WHERE m.filePath = c.filePath\n" +
                "WITH c, max(coalesce(m.complexity, 0)) AS maxComplexity,\n" +
                "     split(toLower(coalesce(collect(DISTINCT m.packageName)[0], '')), '.')[-1] AS last\n" +
                "RETURN c.filePath AS filePath, coalesce(c.commitCount90d, 0) AS commitCount90d,\n" +
                "       c.riskScore AS riskScore, maxComplexity AS complexity,\n" +
                "       CASE WHEN last = 'controller' OR last = 'handler' THEN 'CONTROLLER'\n" +
                "            WHEN last = 'service' THEN 'SERVICE'\n" +
                "            WHEN last = 'repository' OR last = 'dao' OR last = 'mapper' THEN 'REPOSITORY'\n" +
                "            WHEN last = 'dto' OR last = 'model' OR last = 'entity' THEN 'MODEL'\n" +
                "            WHEN last = 'util' OR last = 'config' THEN 'UTILITY'\n" +
                "            ELSE 'UNKNOWN' END AS layerRole\n" +
                "ORDER BY c.riskScore DESC LIMIT $limit",
                Map.of("paths", paths, "limit", (long) limit));

            List<Map<String, Object>> hotspots = new ArrayList<>();
            while (records.hasNext()) {
                var r = records.next();
                Map<String, Object> item = new HashMap<>();
                item.put("filePath", r.get("filePath").asString(""));
                item.put("commitCount90d", r.get("commitCount90d").asInt(0));
                item.put("complexity", r.get("complexity").asInt(0));
                item.put("riskScore", r.get("riskScore").asDouble(0));
                item.put("layerRole", r.get("layerRole").asString("UNKNOWN"));
                hotspots.add(item);
            }

            Map<String, Object> result = new HashMap<>();
            result.put("hotspots", hotspots);
            result.put("total", hotspots.size());
            return ApiResponse.success(result);
        }
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getDomains(
            String projectPath,
            List<String> projectPaths,
            String language) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var domainRecs = session.run(
                "MATCH (d:DomainNode) WHERE d.projectPath IN $paths\n" +
                "OPTIONAL MATCH (d)-[x:INTERACTS_WITH]->(t:DomainNode)\n" +
                "RETURN d.domainId AS id, d.domainName AS name, d.confidence AS confidence,\n" +
                "       d.methodCount AS methodCount, d.classCount AS classCount,\n" +
                "       collect({target: t.domainId, weight: x.weight}) AS interactions\n" +
                "ORDER BY d.domainName",
                Map.of("paths", paths));

            List<Map<String, Object>> domains = new ArrayList<>();
            List<Map<String, Object>> interactions = new ArrayList<>();
            Set<String> seenEdges = new HashSet<>();
            while (domainRecs.hasNext()) {
                var r = domainRecs.next();
                String id = r.get("id").asString();
                Map<String, Object> d = new HashMap<>();
                d.put("id", id);
                d.put("name", r.get("name").asString("未命名"));
                d.put("confidence", r.get("confidence").asDouble(0.0));
                d.put("methodCount", r.get("methodCount").asInt(0));
                d.put("classCount", r.get("classCount").asInt(0));
                domains.add(d);

                // 提取领域间交互边（INTERACTS_WITH）
                for (Object o : r.get("interactions").asList()) {
                    if (!(o instanceof org.neo4j.driver.Value v)) continue;
                    String tgt = v.get("target").asString(null);
                    if (tgt == null) continue;
                    String key = id + "->" + tgt;
                    if (!seenEdges.add(key)) continue;
                    Map<String, Object> edge = new HashMap<>();
                    edge.put("source", id);
                    edge.put("target", tgt);
                    edge.put("weight", v.get("weight").asInt(0));
                    interactions.add(edge);
                }
            }

            Map<String, Object> result = new HashMap<>();
            result.put("domains", domains);
            result.put("interactions", interactions);
            return ApiResponse.success(result);
        }
    }

    /**
     * 领域下钻：返回某领域下的实体类节点列表（通过 Domain -[:BELONGS_TO]-> Class 遍历）。
     * DTO 保持 className/methodCount/description 结构不变。
     */
    public ApiResponse<Map<String, Object>> getDomainClasses(
            String domainId,
            String projectPath,
            List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var recs = session.run(
                "MATCH (d:DomainNode {domainId: $domainId})-[:BELONGS_TO]->(c:Class)\n" +
                "WHERE d.projectPath IN $paths\n" +
                "RETURN c.classId AS classId, c.className AS className,\n" +
                "       coalesce(c.methodCount, 0) AS methodCount, c.description AS description\n" +
                "ORDER BY methodCount DESC, className",
                Map.of("domainId", domainId, "paths", paths));
            List<Map<String, Object>> classes = new ArrayList<>();
            while (recs.hasNext()) {
                var r = recs.next();
                Map<String, Object> cls = new HashMap<>();
                String className = r.get("className").asString();
                cls.put("id", className);           // 虚拟类节点标识（与 classId 的 className 部分一致）
                cls.put("className", className);
                cls.put("methodCount", r.get("methodCount").asInt(0));
                cls.put("description", r.get("description").asString(null));
                classes.add(cls);
            }
            Map<String, Object> result = new HashMap<>();
            result.put("domainId", domainId);
            result.put("classes", classes);
            return ApiResponse.success(result);
        }
    }

    /**
     * 独立触发架构现状分析（领域划分）：异步串行执行，立即返回 taskId，前端轮询状态。
     */
    @PostMapping("/architecture-analysis")
    public ApiResponse<Map<String, Object>> runArchitectureAnalysis(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        List<Map<String, Object>> results = new ArrayList<>();
        try {
            for (String path : paths) {
                Long taskId = architectureAnalysisService.submit(path);
                Map<String, Object> r = new HashMap<>();
                r.put("projectPath", path);
                r.put("taskId", taskId);
                r.put("status", "PENDING");
                results.add(r);
            }
        } catch (IllegalStateException e) {
            // 同项目正在执行/排队中（与 /tasks/generate 的 TASK_RUNNING 409 语义对齐）
            return ApiResponse.error(409, e.getMessage());
        }
        Map<String, Object> result = new HashMap<>();
        result.put("results", results);
        return ApiResponse.success(result);
    }

    /** 查询架构现状分析任务状态（批量，每项目最新一条）。 */
    @GetMapping("/architecture-analysis/status")
    public ApiResponse<List<GenerationTask>> getArchitectureAnalysisStatus(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.success(List.of());
        return ApiResponse.success(generationTaskRepository.findLatestByProjectPaths(paths, "ARCH_ANALYSIS"));
    }

    /**
     * 微服务粒度的拓扑：节点 = :Service 身份（spring.application.name），目标没解析出来的用占位节点；
     * 边 = CALLS_REMOTE 按 调用方服务 × 目标服务 × 协议 聚合，带置信度分布。
     * 与这些项目相关的弱依赖边一条都没有时返回 null，调用方退回按类名聚合的旧口径。
     */
    private Map<String, Object> microserviceTopology(List<String> paths) {
        List<Map<String, Object>> rows = crossServiceFactReader.remoteEdgesAggregated(paths);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, String> serviceOf = new HashMap<>();
        crossServiceFactReader.serviceNames().forEach(
            r -> serviceOf.put(String.valueOf(r.get("projectPath")), String.valueOf(r.get("serviceName"))));

        // 拓扑节点：key = 项目路径；占位节点 key = "svc:" + 目标服务名
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        java.util.function.Function<String, String> nodeName = key -> {
            if (key.startsWith("svc:")) {
                return key.substring(4);
            }
            String name = serviceOf.get(key);
            return name != null ? name : key.substring(key.replace('\\', '/').lastIndexOf('/') + 1);
        };
        Map<String, Map<String, Object>> edges = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            boolean placeholder = "external".equals(String.valueOf(row.get("calleeLanguage")));
            String callerProject = String.valueOf(row.get("callerProject"));
            String calleeKey = placeholder
                ? "svc:" + (row.get("targetService") != null ? row.get("targetService") : row.get("calleeProject"))
                : String.valueOf(row.get("calleeProject"));
            nodes.computeIfAbsent(callerProject, k -> {
                Map<String, Object> n = new HashMap<>();
                n.put("name", nodeName.apply(k));
                n.put("projectPath", k);
                n.put("placeholder", false);
                n.put("language", "java");
                n.put("framework", "");
                return n;
            });
            nodes.computeIfAbsent(calleeKey, k -> {
                Map<String, Object> n = new HashMap<>();
                n.put("name", nodeName.apply(k));
                // 占位节点（目标没解析出来）没有项目；对上的目标节点是真实项目
                n.put("projectPath", placeholder ? null : k);
                n.put("placeholder", placeholder);
                n.put("language", placeholder ? "external" : "java");
                n.put("framework", "");
                return n;
            });
            String edgeKey = callerProject + "\u0001" + calleeKey + "\u0001" + row.get("protocol");
            Map<String, Object> edge = edges.computeIfAbsent(edgeKey, k -> {
                Map<String, Object> e = new HashMap<>();
                e.put("source", nodeName.apply(callerProject));
                e.put("target", nodeName.apply(calleeKey));
                e.put("type", String.valueOf(row.get("protocol")));
                e.put("weight", 0);
                e.put("confidence", new HashMap<String, Integer>());
                return e;
            });
            edge.put("weight", ((Integer) edge.get("weight")) + ((Number) row.get("count")).intValue());
            ((Map<String, Integer>) edge.get("confidence")).merge(String.valueOf(row.get("confidence")),
                ((Number) row.get("count")).intValue(), Integer::sum);
        }

        Map<String, Object> result = new HashMap<>();
        result.put("level", "microservice");
        result.put("services", new ArrayList<>(nodes.values()));
        result.put("edges", new ArrayList<>(edges.values()));
        return result;
    }

    @GetMapping("/service-topology")
    public ApiResponse<Map<String, Object>> getServiceTopology(
            @RequestParam(required = false) String projectPath,
            @RequestParam(required = false) List<String> projectPaths,
            @RequestParam(required = false) String language) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        // 跨服务：存在 CALLS_REMOTE 弱依赖边时返回微服务粒度的拓扑（:Service 身份 + 弱依赖边按协议聚合）；
        // 没有弱依赖边（单体 / 还没接入别的服务）时退回下面按类名聚合的旧口径
        Map<String, Object> micro = microserviceTopology(paths);
        if (micro != null) return ApiResponse.success(micro);

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            var svcRecs = session.run(
                "MATCH (m:Method) WHERE m.projectPath IN $paths AND m.serviceName IS NOT NULL\n" +
                "WITH m.serviceName AS svc, count(m) AS methodCount,\n" +
                "   collect(DISTINCT m.language)[0] AS lang, collect(DISTINCT m.framework)[0] AS fw\n" +
                "RETURN svc, methodCount, lang, fw",
                Map.of("paths", paths));

            List<Map<String, Object>> services = new ArrayList<>();
            while (svcRecs.hasNext()) {
                var r = svcRecs.next();
                Map<String, Object> s = new HashMap<>();
                s.put("name", r.get("svc").asString());
                s.put("methodCount", r.get("methodCount").asInt(0));
                s.put("language", r.get("lang").asString("java"));
                s.put("framework", r.get("fw").asString(""));
                services.add(s);
            }

            var edgeRecs = session.run(
                "MATCH (a:Method)-[r:CALLS]->(b:Method)\n" +
                "WHERE a.projectPath IN $paths AND b.projectPath IN $paths\n" +
                "  AND a.serviceName IS NOT NULL AND b.serviceName IS NOT NULL\n" +
                "  AND a.serviceName <> b.serviceName AND r.bridgeType IS NOT NULL\n" +
                "RETURN a.serviceName AS source, b.serviceName AS target,\n" +
                "       r.bridgeType AS type, count(r) AS weight",
                Map.of("paths", paths));

            List<Map<String, Object>> edges = new ArrayList<>();
            while (edgeRecs.hasNext()) {
                var r = edgeRecs.next();
                Map<String, Object> e = new HashMap<>();
                e.put("source", r.get("source").asString());
                e.put("target", r.get("target").asString());
                e.put("type", r.get("type").asString());
                e.put("weight", r.get("weight").asInt(0));
                edges.add(e);
            }

            // 单体项目无跨服务桥接边（edges 为空）时，services 也是「类名伪装的服务」，无展示意义。
            // 直接返回空 services，让前端显示「单体架构，无跨服务依赖」空态。
            if (edges.isEmpty()) {
                services = List.of();
            }

            Map<String, Object> result = new HashMap<>();
            result.put("services", services);
            result.put("edges", edges);
            return ApiResponse.success(result);
        }
    }

    /** 进程内查询方法(不再是 HTTP 端点):供 MCP 工具 / 架构诊断 / 工作台直调。 */
    public ApiResponse<Map<String, Object>> getBlastRadius(
            String nodeId,
            int maxDepth,
            String projectPath,
            List<String> projectPaths,
            boolean crossService) {
        return blastRadius(nodeId, maxDepth, projectPath, projectPaths, crossService);
    }

    /** 项目内爆炸半径（不含跨服务弱依赖边）：内部调用方保持原语义。 */
    public ApiResponse<Map<String, Object>> getBlastRadius(String nodeId, int maxDepth, String projectPath,
                                                           List<String> projectPaths) {
        return blastRadius(nodeId, maxDepth, projectPath, projectPaths, false);
    }

    /**
     * 爆炸半径。跨服务时上游/下游都沿 CALLS_REMOTE 多算一层：别的微服务隔着 Feign / Dubbo / HTTP / MQ
     * 依赖到这个方法的方法也算进来，受影响入口点按各自所属项目统计。
     */
    private ApiResponse<Map<String, Object>> blastRadius(String nodeId, int maxDepth, String projectPath,
                                                         List<String> projectPaths, boolean crossService) {
        List<String> paths = ProjectPathResolver.resolve(projectPath, projectPaths);
        if (paths.isEmpty()) return ApiResponse.error(400, "projectPath or projectPaths required");

        Map<String, Object> result = new HashMap<>();
        try {
            var node = neo4jMethodNodeRepository.findByNodeId(nodeId);
            if (node.isEmpty()) return ApiResponse.error(404, "Method not found: " + nodeId);
            MethodNode m = node.get();
            XsContext xs = xsContext(crossService);

            Map<String, Object> center = new HashMap<>();
            center.put("nodeId", m.getNodeId());
            center.put("className", m.getClassName());
            center.put("methodName", m.getMethodName());
            center.put("projectPath", m.getProjectPath());
            center.put("serviceName", xs.serviceOf(m.getProjectPath()));
            result.put("centerNode", center);

            int depth = Math.min(maxDepth, 10);
            // 下游调用链 (maxDepth from repo already capped)
            List<MethodNode> callees = new ArrayList<>(neo4jMethodNodeRepository.findCalleesUpToDepth(nodeId, depth));
            // 上游调用者
            List<MethodNode> callers = new ArrayList<>(neo4jMethodNodeRepository.findCallersUpToDepth(nodeId, depth));
            Set<String> calleeIds = callees.stream().map(MethodNode::getNodeId).collect(Collectors.toSet());
            Set<String> callerIds = callers.stream().map(MethodNode::getNodeId).collect(Collectors.toSet());

            // 跨服务：沿 CALLS_REMOTE 再走 depth 跳（跳数混在项目内那部分的深度里，这里只做并集去重）
            int remoteCallees = 0, remoteCallers = 0;
            if (crossService) {
                List<MethodNode> remoteCalleeNodes = new ArrayList<>(), remoteCallerNodes = new ArrayList<>();
                for (Map<String, Object> row : crossServiceFactReader.remoteDescendants(nodeId, depth)) {
                    if (calleeIds.add(String.valueOf(row.get("nodeId")))) {
                        MethodNode n = asMethodNode(row);
                        callees.add(n);
                        remoteCalleeNodes.add(n);
                        remoteCallees++;
                    }
                }
                for (Map<String, Object> row : crossServiceFactReader.remoteAncestors(nodeId, depth)) {
                    if (callerIds.add(String.valueOf(row.get("nodeId")))) {
                        MethodNode n = asMethodNode(row);
                        callers.add(n);
                        remoteCallerNodes.add(n);
                        remoteCallers++;
                    }
                }
                // 弱依赖边对面那个方法在它自己项目里的上游/下游也要算进来：
                // 「调用方服务的哪个接口会调到我」靠的是对面方法往上到它的入口这一段
                for (MethodNode n : remoteCallerNodes) {
                    for (MethodNode c : neo4jMethodNodeRepository.findCallersUpToDepth(n.getNodeId(), depth)) {
                        if (c.getNodeId() != null && callerIds.add(c.getNodeId())) callers.add(c);
                    }
                }
                for (MethodNode n : remoteCalleeNodes) {
                    if ("external".equals(n.getLanguage())) continue; // 占位节点没有下游
                    for (MethodNode c : neo4jMethodNodeRepository.findCalleesUpToDepth(n.getNodeId(), depth)) {
                        if (c.getNodeId() != null && calleeIds.add(c.getNodeId())) callees.add(c);
                    }
                }
            }
            result.put("downstream", Map.of("totalAffectedMethods", callees.size(), "maxDepth", maxDepth,
                "crossServiceMethods", remoteCallees));
            result.put("upstream", Map.of("totalCallers", callers.size(), "maxDepth", maxDepth,
                "crossServiceCallers", remoteCallers));

            // 受影响入口点 — 真实匹配：上游调用者（含中心方法自身）中有 EntryPoint 指向的方法数。
            // 历史实现把"上游调用者数量"当成了入口点数（与 totalCallers 重复、名不副实）。
            // 跨服务时上游方法分布在多个项目里，按各自的项目分别查入口。
            Map<String, Set<String>> idsByPath = new LinkedHashMap<>();
            if (m.getNodeId() != null) {
                idsByPath.computeIfAbsent(m.getProjectPath() != null ? m.getProjectPath() : paths.get(0),
                        k -> new HashSet<>()).add(m.getNodeId());
            }
            for (MethodNode c : callers) {
                if (c.getNodeId() != null) {
                    String p = c.getProjectPath() != null ? c.getProjectPath() : paths.get(0);
                    idsByPath.computeIfAbsent(p, k -> new HashSet<>()).add(c.getNodeId());
                }
            }
            int entryCount = 0;
            Map<String, Integer> entriesByService = new LinkedHashMap<>();
            List<EntryPointNode> allAffectedEntries = new ArrayList<>();
            for (Map.Entry<String, Set<String>> e : idsByPath.entrySet()) {
                // 同一个方法可能既有 HTTP 入口又登记了机机接口契约（提供方实现共享 API）：受影响的是同一个端点，按方法去重
                List<EntryPointNode> entries = neo4jEntryPointNodeRepository
                        .findByMethodNodeIds(e.getKey(), new ArrayList<>(e.getValue()));
                allAffectedEntries.addAll(entries);
                int n = (int) entries.stream()
                        .map(ep -> ep.getMethodNodeId() != null ? ep.getMethodNodeId() : ep.getEntryId())
                        .distinct().count();
                entryCount += n;
                entriesByService.merge(xs.serviceOf(e.getKey()) != null ? xs.serviceOf(e.getKey()) : e.getKey(), n, Integer::sum);
            }
            result.put("affectedEntryPoints", entryCount);
            result.put("affectedEntryPointsByService", entriesByService);

            // 受影响前端调用点（CALLS_BACKEND 反向）：改后端接口，前端页面自然带出
            List<String> affectedEntryIds = allAffectedEntries.stream()
                    .map(EntryPointNode::getEntryId).filter(Objects::nonNull).distinct().toList();
            List<Neo4jApiClientNodeRepository.FrontendCallerRow> affectedFrontendCallers = affectedEntryIds.isEmpty() ? List.of()
                    : neo4jApiClientNodeRepository.findFrontendCallersByEntryIds(affectedEntryIds);
            Set<String> affectedFrontendComponents = new LinkedHashSet<>();
            for (Neo4jApiClientNodeRepository.FrontendCallerRow row : affectedFrontendCallers) {
                if (row.componentName() != null && !row.componentName().isBlank()) {
                    affectedFrontendComponents.add(row.projectPath() + " :: " + row.componentName());
                }
            }
            result.put("affectedFrontendCallers", affectedFrontendCallers);
            result.put("affectedFrontendComponents", new ArrayList<>(affectedFrontendComponents));

            Set<String> affectedServices = new LinkedHashSet<>();
            affectedServices.add(xs.serviceOf(m.getProjectPath()));
            callees.forEach(c -> affectedServices.add(xs.serviceOf(c.getProjectPath())));
            callers.forEach(c -> affectedServices.add(xs.serviceOf(c.getProjectPath())));
            affectedServices.remove(null);
            result.put("affectedServices", new ArrayList<>(affectedServices));
            result.put("crossService", crossService && (remoteCallees + remoteCallers) > 0);

            Map<String, Object> riskSummary = new HashMap<>();
            int totalImpact = callees.size() + callers.size();
            riskSummary.put("overallRisk", totalImpact > 100 ? "HIGH" : totalImpact > 30 ? "MEDIUM" : "LOW");
            List<String> reasons = new ArrayList<>();
            reasons.add("影响 " + callees.size() + " 个下游方法");
            reasons.add("被 " + callers.size() + " 个上游调用者依赖");
            reasons.add("涉及约 " + entryCount + " 个上游入口点");
            if (!affectedFrontendCallers.isEmpty()) {
                reasons.add("涉及 " + affectedFrontendCallers.size() + " 个前端调用点 / " + affectedFrontendComponents.size()
                        + " 个页面组件（跨层边 CALLS_BACKEND）");
            }
            if (remoteCallees + remoteCallers > 0) {
                reasons.add("跨服务波及 " + remoteCallers + " 个上游方法 / " + remoteCallees + " 个下游方法（弱依赖边，"
                    + "涉及服务 " + String.join("、", affectedServices) + "）");
            }
            riskSummary.put("reasons", reasons);
            result.put("riskSummary", riskSummary);
            result.put("suggestedTests", deriveSuggestedTests(m, callees.size(), callers.size(), entryCount));

            return ApiResponse.success(result);
        } catch (Exception e) {
            return ApiResponse.error(500, "Blast radius query failed: " + e.getMessage());
        }
    }

    /** 把 Neo4jClient 读出来的一行方法信息包成 MethodNode（爆炸半径的跨服务并集用）。 */
    private static MethodNode asMethodNode(Map<String, Object> row) {
        MethodNode n = new MethodNode();
        n.setNodeId(str(row.get("nodeId")));
        n.setClassName(str(row.get("className")));
        n.setMethodName(str(row.get("methodName")));
        n.setSignature(str(row.get("signature")));
        n.setProjectPath(str(row.get("projectPath")));
        n.setLanguage(str(row.get("language")));
        return n;
    }

    /**
     * 基于爆炸半径推导测试建议：中心方法单测 + 下游集成测试 + 上游回归测试 + 入口点端到端测试。
     * 无受影响入口点时返回空数组（spec: 无受影响入口点时的建议）。
     */
    private List<String> deriveSuggestedTests(MethodNode center, int downstreamCount, int upstreamCount, int entryCount) {
        List<String> tests = new ArrayList<>();
        if (entryCount == 0) {
            return tests;
        }
        tests.add("单元测试: " + center.getClassName() + "." + center.getMethodName() + "() — 覆盖核心逻辑分支");
        if (downstreamCount > 0) {
            tests.add("集成测试: 验证 " + downstreamCount + " 个下游受影响方法的调用契约");
        }
        if (upstreamCount > 0) {
            tests.add("回归测试: 验证 " + upstreamCount + " 个上游调用者的行为不变");
        }
        tests.add("端到端测试: 覆盖 " + entryCount + " 个受影响入口点的业务场景");
        return tests;
    }

    /**
     * 幽灵方法归档批处理（决策三 A，2026-12-18 用户拍板）：类名口径——
     * 解析现存源码的类全限定名集合，className 命中的 archived 方法复活（清标记），
     * 未命中的方法删业务边 + 打 archived 标记（保留节点与向量，读取侧统一过滤）。
     * 相比 filePath 口径不受旧图路径格式差异影响。管理员专用。
     */
    @PostMapping("/archive-stale")
    public ApiResponse<Map<String, Object>> archiveStale(HttpServletRequest request,
                                                         @RequestBody Map<String, String> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("仅管理员可执行幽灵归档").build();
        }
        String projectPath = body.get("projectPath");
        if (projectPath == null || projectPath.isBlank()) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("projectPath 不能为空").build();
        }
        projectPath = PathUtils.normalize(ProjectPathResolver.resolveSingle(projectPath, null));
        try {
            Map<String, Object> result = knowledgeGraphBuilder.archiveStaleByClasses(projectPath);
            log.info("[ArchiveStale] 类名口径批处理完成: {}", result);
            return ApiResponse.success(result);
        } catch (Exception e) {
            log.error("[ArchiveStale] 归档失败 project={}: {}", projectPath, e.getMessage(), e);
            return ApiResponse.<Map<String, Object>>builder().code(500).message("归档失败：" + e.getMessage()).build();
        }
    }

    /** 诊断（决策三 A 排障用，管理员）：直查 Method 节点原始字段样例，确认 className/archived 实际值。 */
    @GetMapping("/debug/stale-sample")
    public ApiResponse<List<Map<String, Object>>> staleSample(HttpServletRequest request,
                                                               @RequestParam String projectPath) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(403).message("仅管理员").build();
        }
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            String p = PathUtils.normalize(ProjectPathResolver.resolveSingle(projectPath, null));
            List<Map<String, Object>> rows = new ArrayList<>();
            rows.add(Map.of("query", "totalMethods",
                    "value", String.valueOf(session.run("MATCH (m:Method) RETURN count(m) AS c").single().get("c"))));
            rows.add(Map.of("query", "totalByProjectPath",
                    "value", String.valueOf(session.run("MATCH (m:Method {projectPath: $p}) RETURN count(m) AS c", Map.of("p", p)).single().get("c"))));
            rows.add(Map.of("query", "sampleAny",
                    "value", session.run("MATCH (m:Method) RETURN m.projectPath AS pp, m.className AS cn, m.archived AS ar LIMIT 6")
                            .list(r -> String.valueOf(r.get("pp")) + " | " + String.valueOf(r.get("cn")) + " | arch=" + String.valueOf(r.get("ar"))).toString()));
            rows.add(Map.of("query", "sampleByPath",
                    "value", session.run("MATCH (m:Method {projectPath: $p}) RETURN m.className AS cn, m.archived AS ar LIMIT 6", Map.of("p", p))
                            .list(r -> String.valueOf(r.get("cn")) + " | arch=" + String.valueOf(r.get("ar"))).toString()));
            rows.add(Map.of("query", "distinctProjectPaths",
                    "value", session.run("MATCH (m:Method) WHERE m.projectPath CONTAINS 'hisi_dev_tool' RETURN DISTINCT m.projectPath AS pp LIMIT 10")
                            .list(r -> String.valueOf(r.get("pp"))).toString()));
            return ApiResponse.success(rows);
        } catch (Exception e) {
            return ApiResponse.<List<Map<String, Object>>>builder().code(500).message("查询失败：" + e.getMessage()).build();
        }
    }
}
