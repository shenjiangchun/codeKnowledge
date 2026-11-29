package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 合入影响分析的影响面：按变更文件对应的类，查「哪些入口的调用链会经过这个类」。
 *
 * <p>跨服务（{@code merge-analysis.cross-service.enabled}，默认开）：调用链沿 CALLS 与 CALLS_REMOTE 两种边走，
 * 别的微服务隔着 Feign / Dubbo / HTTP / MQ 调进来的入口也算受影响——改了提供方的一个公共方法，
 * 调用方服务的接口会一起列出来，并标出所属服务。
 *
 * <p>前端（CALLS_BACKEND 跨层边）：受影响的 HTTP 入口反查前端调用点与组件，改后端接口自然带出受影响页面。
 */
@Service
@Slf4j
public class ImpactAnalysisService {

    private final KgMcpClient kgClient;
    private final AgentLlmClient llm;
    private final Neo4jApiClientNodeRepository apiClientNodeRepository;
    private final boolean crossServiceEnabled;

    public ImpactAnalysisService(KgMcpClient kgClient, AgentLlmClient llm,
                                 Neo4jApiClientNodeRepository apiClientNodeRepository,
                                 @Value("${merge-analysis.cross-service.enabled:true}") boolean crossServiceEnabled) {
        this.kgClient = kgClient;
        this.llm = llm;
        this.apiClientNodeRepository = apiClientNodeRepository;
        this.crossServiceEnabled = crossServiceEnabled;
    }

    private static final String SYSTEM_PROMPT = """
            你是代码影响分析专家。根据变更文件的 diff 信息和知识图谱分析结果，
            评估代码变更对系统的业务影响。输出纯 JSON（不要 markdown 包装），格式:
            {"businessImpactSummary": "...", "riskLevel": "HIGH|MEDIUM|LOW"}
            """;

    /** 提示词里最多列这么多条受影响入口/调用链边，再多只给计数，避免几百个入口把输入撑爆。 */
    private static final int MAX_PROMPT_ENTRIES = 80;
    private static final int MAX_PROMPT_EDGES = 60;

    @SuppressWarnings("unchecked")
    public ImpactResult analyze(String projectPath, DiffResult diffResult) {
        return analyze(projectPath, diffResult, null);
    }

    /** 带上驳回反馈重新评估：反馈拼进提示词，其余流程不变。 */
    @SuppressWarnings("unchecked")
    public ImpactResult analyze(String projectPath, DiffResult diffResult, String hitlFeedback) {
        log.info("[ImpactAnalysis] Analyzing {} changed files for projectPath={} crossService={}",
                diffResult.getTotalFiles(), projectPath, crossServiceEnabled);

        String scope = normalize(projectPath);
        // 同一个方法可能既是 HTTP 入口又登记了机机接口契约：受影响的是同一个端点，按「项目 + 方法」去重，HTTP 入口优先
        Map<String, ImpactResult.AffectedEntryPoint> entryByMethod = new LinkedHashMap<>();
        Map<String, ImpactResult.CallChainEdge> edgeByKey = new LinkedHashMap<>();
        Set<String> changedClasses = new LinkedHashSet<>();

        for (DiffResult.FileDiff file : diffResult.getFiles()) {
            String filePath = file.getFilePath();
            if (!filePath.endsWith(".java") && !filePath.endsWith(".py")) {
                log.debug("[ImpactAnalysis] Skipping non-source file: {}", filePath);
                continue;
            }

            String className = filePathToClassName(filePath);
            if (className.isEmpty()) {
                log.warn("[ImpactAnalysis] Could not extract className from filePath={}", filePath);
                continue;
            }
            changedClasses.add(className);

            log.info("[ImpactAnalysis] File={} → className={}", filePath, className);

            try {
                List<String> projectPaths = scope == null ? List.of() : List.of(projectPath);

                List<Entry> roots = kgClient.entriesAffectingClass(className, projectPaths, crossServiceEnabled);
                log.info("[ImpactAnalysis] entriesAffectingClass(className={}, crossService={}) → {} entry points",
                        className, crossServiceEnabled, roots.size());
                for (Entry entry : roots) {
                    ImpactResult.AffectedEntryPoint ep = toAffected(entry, scope);
                    if (ep.getNodeId() == null) continue;
                    String key = nz(ep.getProjectPath()) + "|" + ep.getNodeId();
                    ImpactResult.AffectedEntryPoint prev = entryByMethod.get(key);
                    if (prev == null || (isHttp(ep) && !isHttp(prev))) entryByMethod.put(key, ep);
                }

                List<Entry> callers = kgClient.callersOfClass(className, projectPath, 3, crossServiceEnabled);
                log.info("[ImpactAnalysis] callersOfClass(className={}, depth=3, crossService={}) → {} upstream callers",
                        className, crossServiceEnabled, callers.size());
                for (Entry caller : callers) {
                    boolean remote = isOtherProject(caller.projectPath(), scope);
                    String edgeKey = caller.nodeId() + "->" + className;
                    edgeByKey.put(edgeKey, ImpactResult.CallChainEdge.builder()
                            .callerId(caller.nodeId())
                            .callerName(caller.className() + "." + caller.methodName())
                            .calleeId(className)
                            .calleeName(filePath)
                            // 跨服务的调用方是经机机接口（Feign / Dubbo / HTTP / MQ）依赖进来的
                            .callType(remote ? "CROSS_SERVICE" : caller.type())
                            .build());
                }
            } catch (Exception e) {
                log.warn("[ImpactAnalysis] KG query failed for className={} projectPath={}: {}", className, projectPath, e.getMessage());
            }
        }

        List<ImpactResult.AffectedEntryPoint> allEntryPoints = new ArrayList<>(entryByMethod.values());
        List<ImpactResult.CallChainEdge> allEdges = new ArrayList<>(edgeByKey.values());
        int crossServiceEntries = (int) allEntryPoints.stream().filter(ep -> Boolean.TRUE.equals(ep.getCrossService())).count();

        // 受影响前端调用点（CALLS_BACKEND 反向）：受影响的 HTTP 入口被哪些前端页面调用
        List<String> httpEntryIds = allEntryPoints.stream()
                .filter(ImpactAnalysisService::isHttp)
                .map(ImpactResult.AffectedEntryPoint::getNodeId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        List<ImpactResult.FrontendCaller> affectedFrontendCallers = httpEntryIds.isEmpty() ? List.of()
                : apiClientNodeRepository.findFrontendCallersByEntryIds(httpEntryIds).stream()
                    .map(r -> ImpactResult.FrontendCaller.builder()
                        .entryId(r.entryId())
                        .url(r.url())
                        .sourceFile(r.sourceFile())
                        .componentName(r.componentName())
                        .projectPath(r.projectPath())
                        .confidence(r.confidence())
                        .build())
                    .toList();
        // 受影响的服务：当前项目排最前，其余按出现顺序
        List<String> affectedServices = new ArrayList<>();
        allEntryPoints.stream()
            .sorted(Comparator.comparing(ep -> Boolean.TRUE.equals(ep.getCrossService())))
            .map(ImpactResult.AffectedEntryPoint::getServiceName)
            .filter(Objects::nonNull)
            .distinct()
            .forEach(affectedServices::add);

        log.info("[ImpactAnalysis] Total: {} entry points ({} from other services), {} call chain edges, "
                        + "{} frontend callers, services={}",
                allEntryPoints.size(), crossServiceEntries, allEdges.size(), affectedFrontendCallers.size(), affectedServices);

        String businessImpactSummary = "No LLM analysis available";
        String riskLevel = deriveRiskLevel(diffResult, allEntryPoints.size());

        if (llm.isAvailable()) {
            try {
                String userPrompt = buildPrompt(diffResult, allEntryPoints, allEdges, affectedServices, crossServiceEntries, hitlFeedback);
                Map<String, Object> response = llm.completeJson(SYSTEM_PROMPT, userPrompt, 2048);
                businessImpactSummary = String.valueOf(response.getOrDefault("businessImpactSummary", businessImpactSummary));
                riskLevel = String.valueOf(response.getOrDefault("riskLevel", riskLevel));
            } catch (Exception e) {
                log.warn("[ImpactAnalysis] LLM analysis failed: {}", e.getMessage());
            }
        }

        return ImpactResult.builder()
                .affectedEntryPoints(allEntryPoints)
                .callChainEdges(allEdges)
                .affectedFrontendCallers(affectedFrontendCallers)
                .businessImpactSummary(businessImpactSummary)
                .riskLevel(riskLevel)
                .crossServiceEntryCount(crossServiceEntries)
                .affectedServices(affectedServices)
                .build();
    }

    private static ImpactResult.AffectedEntryPoint toAffected(Entry e, String scope) {
        return ImpactResult.AffectedEntryPoint.builder()
                .nodeId(e.nodeId())
                .entryType(e.type())
                .className(e.className())
                .methodName(e.methodName())
                .httpMethod(e.httpMethod())
                .urlPattern(e.urlPattern())
                .projectPath(e.projectPath())
                .serviceName(e.serviceName() != null ? e.serviceName() : dirName(e.projectPath()))
                .entryKey(e.entryKey())
                .crossService(isOtherProject(e.projectPath(), scope))
                .build();
    }

    private static boolean isHttp(ImpactResult.AffectedEntryPoint ep) {
        return "HTTP".equalsIgnoreCase(ep.getEntryType()) || "FASTAPI_ROUTE".equalsIgnoreCase(ep.getEntryType());
    }

    private static boolean isOtherProject(String projectPath, String scope) {
        String p = normalize(projectPath);
        return p != null && scope != null && !p.equals(scope);
    }

    private static String normalize(String p) {
        if (p == null || p.isBlank()) return null;
        return com.huawei.hisi.utils.PathUtils.normalize(p);
    }

    private static String dirName(String projectPath) {
        if (projectPath == null) return null;
        String p = projectPath.replace('\\', '/');
        return p.substring(p.lastIndexOf('/') + 1);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private String filePathToClassName(String filePath) {
        String normalized = filePath.replace('\\', '/');
        int srcIdx = normalized.indexOf("src/main/java/");
        if (srcIdx >= 0) {
            String relative = normalized.substring(srcIdx + "src/main/java/".length());
            return relative.replace(".java", "").replace('/', '.');
        }
        if (normalized.endsWith(".py")) {
            return normalized.replace(".py", "").replace('/', '.');
        }
        return "";
    }

    private String deriveRiskLevel(DiffResult diffResult, int entryPointCount) {
        int totalChanges = diffResult.getTotalAdditions() + diffResult.getTotalDeletions();
        if (totalChanges > 500 || entryPointCount > 10) return "HIGH";
        if (totalChanges > 100 || entryPointCount > 3) return "MEDIUM";
        return "LOW";
    }

    private String buildPrompt(DiffResult diffResult, List<ImpactResult.AffectedEntryPoint> entryPoints,
                               List<ImpactResult.CallChainEdge> edges, List<String> services,
                               int crossServiceEntries, String hitlFeedback) {
        StringBuilder sb = new StringBuilder();
        sb.append("变更概述:\n");
        sb.append(String.format("- 分支: %s → %s\n", diffResult.getSourceBranch(), diffResult.getTargetBranch()));
        sb.append(String.format("- 变更文件数: %d, 新增行: %d, 删除行: %d\n",
                diffResult.getTotalFiles(), diffResult.getTotalAdditions(), diffResult.getTotalDeletions()));
        sb.append("\n变更文件:\n");
        for (DiffResult.FileDiff file : diffResult.getFiles()) {
            sb.append(String.format("- %s [%s] (+%d/-%d)\n",
                    file.getFilePath(), file.getChangeType(), file.getAdditions(), file.getDeletions()));
        }
        if (!entryPoints.isEmpty()) {
            sb.append(String.format("%n受影响的入口点共 %d 个（其中 %d 个来自别的微服务），涉及服务: %s%n",
                    entryPoints.size(), crossServiceEntries, String.join("、", services)));
            int shown = 0;
            for (var ep : entryPoints) {
                if (shown++ >= MAX_PROMPT_ENTRIES) {
                    sb.append(String.format("- ...（其余 %d 个入口略）%n", entryPoints.size() - MAX_PROMPT_ENTRIES));
                    break;
                }
                sb.append(String.format("- [%s]%s %s.%s", ep.getEntryType(),
                        Boolean.TRUE.equals(ep.getCrossService()) ? "（跨服务 " + ep.getServiceName() + "）" : "",
                        ep.getClassName(), ep.getMethodName()));
                if (ep.getUrlPattern() != null) sb.append(" (").append(nz(ep.getHttpMethod())).append(' ').append(ep.getUrlPattern()).append(')');
                sb.append('\n');
            }
        }
        if (!edges.isEmpty()) {
            long crossEdges = edges.stream().filter(e -> "CROSS_SERVICE".equals(e.getCallType())).count();
            sb.append(String.format("%n调用链上游（会调到变更类的方法）共 %d 个，其中 %d 个来自别的微服务%n", edges.size(), crossEdges));
            int shown = 0;
            for (var e : edges) {
                if (shown++ >= MAX_PROMPT_EDGES) {
                    sb.append(String.format("- ...（其余 %d 条略）%n", edges.size() - MAX_PROMPT_EDGES));
                    break;
                }
                sb.append("- ").append(e.getCallerName()).append(" → ").append(e.getCalleeName()).append('\n');
            }
        }
        if (crossServiceEntries > 0) {
            sb.append("\n注意：本次变更会波及上面列出的其他微服务的接口，评估业务影响与风险时必须把它们算进去。\n");
        }
        if (hitlFeedback != null && !hitlFeedback.isBlank()) {
            sb.append("\n上一轮结论被驳回，反馈如下，请据此重新评估影响与风险：\n").append(hitlFeedback).append('\n');
        }
        return sb.toString();
    }
}
