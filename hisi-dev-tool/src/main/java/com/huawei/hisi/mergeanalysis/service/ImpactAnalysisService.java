package com.huawei.hisi.mergeanalysis.service;

import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.ram.kg.GraphFreshness;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.SourceFreshness;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.nodes.ProjectFactsScanner;
import com.huawei.hisi.agentflow.AgentLlmClient;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 合入影响分析的影响面：按变更文件对应的类，查「哪些入口的调用链会经过这个类」。
 *
 * <p>跨服务（{@code merge-analysis.cross-service.enabled}，默认开）：调用链沿 CALLS 与 CALLS_REMOTE 两种边走，
 * 别的微服务隔着 Feign / Dubbo / HTTP / MQ 调进来的入口也算受影响——改了提供方的一个公共方法，
 * 调用方服务的接口会一起列出来，并标出所属服务。
 *
 * <p>前端（CALLS_BACKEND 跨层边）：受影响的 HTTP 入口反查前端调用点与组件，改后端接口自然带出受影响页面。
 *
 * <p>F09 / F11：查出来的入口先分三类再交给模型和测试范围——
 * <ol>
 *   <li>所属的类被这次合并删掉的 → 「将被移除的接口」（{@code removedEntryPoints}），合并后不复存在，不做回归；</li>
 *   <li>所属的类在当前源码里已经不存在的（图谱过期）→ 过滤掉，写明个数和举例；</li>
 *   <li>其余 → {@code affectedEntryPoints}，照旧做影响评估和回归用例。</li>
 * </ol>
 * 报告开头（{@code reportHeader}）写明图谱新鲜度和合并冲突结论。
 */
@Service
@Slf4j
public class ImpactAnalysisService {

    private final KgMcpClient kgClient;
    private final AgentLlmClient llm;
    private final Neo4jApiClientNodeRepository apiClientNodeRepository;
    private final boolean crossServiceEnabled;
    /** 图谱新鲜度（F11）。可为 null：旧构造器路径、单测——这时照旧过滤过期入口，只是图谱 / 代码的提交如实写「读不到」 */
    private final GraphFreshness graphFreshness;

    /** 旧签名，保留给既有调用方：不接图库（读不到图谱的构建提交），其余行为相同。 */
    public ImpactAnalysisService(KgMcpClient kgClient, AgentLlmClient llm,
                                 Neo4jApiClientNodeRepository apiClientNodeRepository,
                                 @Value("${merge-analysis.cross-service.enabled:true}") boolean crossServiceEnabled) {
        this(kgClient, llm, apiClientNodeRepository, crossServiceEnabled, null);
    }

    @Autowired
    public ImpactAnalysisService(KgMcpClient kgClient, AgentLlmClient llm,
                                 Neo4jApiClientNodeRepository apiClientNodeRepository,
                                 @Value("${merge-analysis.cross-service.enabled:true}") boolean crossServiceEnabled,
                                 GraphFreshness graphFreshness) {
        this.kgClient = kgClient;
        this.llm = llm;
        this.apiClientNodeRepository = apiClientNodeRepository;
        this.crossServiceEnabled = crossServiceEnabled;
        this.graphFreshness = graphFreshness;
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
        Set<String> deletedClasses = new LinkedHashSet<>();
        /** 这次合并改过或新增的类：合并后的代码里一定有，不参与「类已不存在」的过滤 */
        Set<String> presentClasses = new LinkedHashSet<>();

        for (DiffResult.FileDiff file : diffResult.getFiles()) {
            String filePath = file.getFilePath();
            if (!filePath.endsWith(".java") && !filePath.endsWith(".kt") && !filePath.endsWith(".py")) {
                log.debug("[ImpactAnalysis] Skipping non-source file: {}", filePath);
                continue;
            }

            String className = filePathToClassName(filePath);
            if (className.isEmpty()) {
                log.warn("[ImpactAnalysis] Could not extract className from filePath={}", filePath);
                continue;
            }
            if (isDeleted(file)) {
                deletedClasses.add(className);
            } else {
                presentClasses.add(className);
            }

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

        List<ImpactResult.AffectedEntryPoint> candidates = new ArrayList<>(entryByMethod.values());

        // 1) 将被移除的接口：所属的类被这次合并删掉、或者类还在但入口方法被删，合并后不复存在，不需要回归
        Map<String, Set<String>> deletedMethods = deletedMethodsByClass(diffResult);
        List<ImpactResult.AffectedEntryPoint> removedEntryPoints = new ArrayList<>();
        List<ImpactResult.AffectedEntryPoint> remaining = new ArrayList<>();
        for (ImpactResult.AffectedEntryPoint ep : candidates) {
            (removedEntry(ep, deletedClasses, deletedMethods) ? removedEntryPoints : remaining).add(ep);
        }

        // 2) 图谱新鲜度：类在当前源码里已经不存在的入口过滤掉，并记下图谱 / 代码各自的提交
        StaleFilter stale = filterStale(projectPath, remaining, edgeByKey.values(), presentClasses);
        List<ImpactResult.AffectedEntryPoint> allEntryPoints = stale.entries();

        // 调用链上游同理：调用方所在的类被这次合并删掉的，不算数（源码里已经不存在的在上面一并过滤了）
        List<ImpactResult.CallChainEdge> allEdges = stale.edges().stream()
                .filter(e -> !classDeleted(callerClass(e), deletedClasses))
                .toList();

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

        log.info("[ImpactAnalysis] Total: {} entry points kept ({} from other services), {} removed by this merge, "
                        + "{} stale filtered, {} call chain edges, {} frontend callers, services={}",
                allEntryPoints.size(), crossServiceEntries, removedEntryPoints.size(), stale.staleEntries(),
                allEdges.size(), affectedFrontendCallers.size(), affectedServices);

        String businessImpactSummary = "No LLM analysis available";
        String riskLevel = deriveRiskLevel(diffResult, allEntryPoints.size());

        if (llm.isAvailable()) {
            try {
                String userPrompt = buildPrompt(diffResult, allEntryPoints, allEdges, affectedServices, crossServiceEntries,
                        hitlFeedback, removedEntryPoints, stale);
                Map<String, Object> response = llm.completeJson(SYSTEM_PROMPT, userPrompt, 2048);
                businessImpactSummary = String.valueOf(response.getOrDefault("businessImpactSummary", businessImpactSummary));
                riskLevel = String.valueOf(response.getOrDefault("riskLevel", riskLevel));
            } catch (Exception e) {
                log.warn("[ImpactAnalysis] LLM analysis failed: {}", e.getMessage());
            }
        }

        ImpactResult result = ImpactResult.builder()
                .affectedEntryPoints(allEntryPoints)
                .callChainEdges(allEdges)
                .affectedFrontendCallers(affectedFrontendCallers)
                .businessImpactSummary(businessImpactSummary)
                .riskLevel(riskLevel)
                .crossServiceEntryCount(crossServiceEntries)
                .affectedServices(affectedServices)
                .mergeConflict(diffResult.getMergeConflict())
                .removedEntryPoints(removedEntryPoints)
                .removedEntryCount(removedEntryPoints.size())
                .removedEntryNote(removedEntryPoints.isEmpty() ? null : ImpactResult.REMOVED_ENTRY_NOTE)
                .freshness(GraphFreshness.toMap(stale.freshness()))
                .freshnessSummary(stale.freshness().summary())
                .staleEntryPointsFiltered(stale.staleEntries())
                .staleEntryPointExamples(stale.entryExamples())
                .staleClassExamples(stale.classExamples())
                .build();
        result.setReportHeader(reportHeader(result));
        return result;
    }

    // ─────────────────────── F09 / F11：分类、过滤、报告开头 ───────────────────────

    /** 过期过滤的结果：留下的入口与调用链边、新鲜度结论、被过滤的入口个数与举例、已不存在的类（全限定名）。 */
    record StaleFilter(List<ImpactResult.AffectedEntryPoint> entries, Collection<ImpactResult.CallChainEdge> edges,
                       ProjectFactsScanner.Freshness freshness,
                       int staleEntries, List<String> entryExamples, List<String> classExamples,
                       Set<String> missingClasses) {
    }

    /** 调用链边里调用方所在的类（{@code callerName} 是 {@code 类.方法}，取最后一个点之前）。取不出时为 null。 */
    static String callerClass(ImpactResult.CallChainEdge edge) {
        String name = edge == null ? null : edge.getCallerName();
        if (name == null || name.isBlank()) {
            return null;
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : null;
    }

    private static boolean isDeleted(DiffResult.FileDiff file) {
        return "DELETE".equalsIgnoreCase(file.getChangeType());
    }

    /** 入口所属的类（含嵌套类 {@code Outer$Inner}）在不在这次合并删掉的类里。 */
    static boolean classDeleted(String className, Set<String> deletedClasses) {
        if (className == null || className.isBlank() || deletedClasses.isEmpty()) {
            return false;
        }
        String name = className.strip();
        if (deletedClasses.contains(name)) {
            return true;
        }
        int dollar = name.indexOf('$');
        return dollar > 0 && deletedClasses.contains(name.substring(0, dollar));
    }

    /**
     * 被删行上的方法签名：`-` 开头，可带修饰符与返回类型，以「名字(` 收尾；带分号的行（调用、`for`、语句）不算，
     * 注解行和注释行也匹配不上。这样「类还在、只是入口方法被这次合并删掉」也能进「将被移除的接口」。
     */
    private static final Pattern DELETED_METHOD_SIGNATURE = Pattern.compile(
            "^-\\s*(?:(?:public|protected|private|static|final|synchronized|native|default|abstract)\\s+)*"
                    + "(?:[A-Za-z0-9_$<>\\[\\]?.,]+\\s+)?([A-Za-z_$][A-Za-z0-9_$]*)\\s*\\([^;]*$");

    /** 控制流关键字：`if (`、`for (` 这类被删行不算法签名 */
    private static final Set<String> NOT_METHODS =
            Set.of("if", "for", "while", "switch", "catch", "return", "new", "throw", "do", "else", "try");

    /** 这次合并从「改了但没删的文件」里删掉的方法名，按类名分组；整个文件被删的走 {@link #classDeleted}。 */
    static Map<String, Set<String>> deletedMethodsByClass(DiffResult diff) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (diff == null || diff.getFiles() == null) {
            return out;
        }
        for (DiffResult.FileDiff file : diff.getFiles()) {
            if ("DELETE".equalsIgnoreCase(file.getChangeType())) {
                continue;
            }
            String patch = file.getPatch();
            if (patch == null || patch.isBlank()) {
                continue;
            }
            String className = filePathToClassName(file.getFilePath());
            if (className.isEmpty()) {
                continue;
            }
            for (String line : patch.split("\\r?\\n")) {
                Matcher m = DELETED_METHOD_SIGNATURE.matcher(line);
                if (m.matches() && !NOT_METHODS.contains(m.group(1))) {
                    out.computeIfAbsent(className, k -> new LinkedHashSet<>()).add(m.group(1));
                }
            }
        }
        return out;
    }

    /** 入口方法在不在「改了但没删的文件」的删除段里（类还在、入口方法被删，合并后同样不复存在）。 */
    static boolean methodDeleted(ImpactResult.AffectedEntryPoint ep, Map<String, Set<String>> deletedMethodsByClass) {
        if (ep == null || ep.getMethodName() == null || deletedMethodsByClass.isEmpty()) {
            return false;
        }
        return deletedMethodsByClass.getOrDefault(ep.getClassName(), Set.of()).contains(ep.getMethodName());
    }

    /** 将被移除的接口：整个类被删，或者类还在、入口方法被删。 */
    static boolean removedEntry(ImpactResult.AffectedEntryPoint ep, Set<String> deletedClasses,
                                Map<String, Set<String>> deletedMethodsByClass) {
        return classDeleted(ep.getClassName(), deletedClasses) || methodDeleted(ep, deletedMethodsByClass);
    }

    /**
     * 过滤掉所属的类在当前源码里已经不存在的入口和调用链上游。扫描不了（目录不可读、不是 Java / Kotlin 仓库）时不过滤，
     * 如实写「扫描不适用」。{@code presentClasses}（这次合并改过或新增的类）不参与过滤：合并后的代码里一定有它们，
     * 而当前检出的分支上可能还没有。
     */
    private StaleFilter filterStale(String projectPath, List<ImpactResult.AffectedEntryPoint> entries,
                                    Collection<ImpactResult.CallChainEdge> edges, Set<String> presentClasses) {
        // 过滤只看文件系统，不依赖图库；没有接入 GraphFreshness 时新鲜度那句话如实写「读不到」
        boolean wired = graphFreshness != null;
        SourceFreshness.Index index;
        try {
            index = SourceFreshness.index(V8Identity.javaPath(projectPath));
        } catch (RuntimeException e) {
            log.warn("[ImpactAnalysis] 源码索引建不起来，跳过过期入口过滤: {}", e.getMessage());
            index = SourceFreshness.index(null);
        }
        boolean applicable = !index.isEmpty();
        if (!applicable) {
            ProjectFactsScanner.Freshness freshness = wired
                    ? graphFreshness.freshness(projectPath, false, 0, List.of())
                    : GraphFreshness.withoutCheckpoint(projectPath, false, 0, List.of());
            return new StaleFilter(entries, edges, freshness, 0, List.of(), List.of(), Set.of());
        }

        // 要查的类：入口所属的类 + 调用链上游调用方所在的类；这次合并改过或新增的类不用查
        List<String> classNames = Stream.concat(
                        entries.stream().map(ImpactResult.AffectedEntryPoint::getClassName),
                        edges.stream().map(ImpactAnalysisService::callerClass))
                .filter(Objects::nonNull)
                .filter(name -> !name.isBlank() && !presentClasses.contains(outerName(name)))
                .distinct()
                .toList();
        SourceFreshness.Result check = SourceFreshness.check(index, classNames);
        Set<String> missing = new LinkedHashSet<>();
        for (String name : check.missing()) {
            missing.add(name.strip());
        }
        List<ImpactResult.AffectedEntryPoint> fresh = entries.stream()
                .filter(ep -> ep.getClassName() == null || !missing.contains(ep.getClassName().strip()))
                .toList();
        int staleEntries = entries.size() - fresh.size();
        if (staleEntries > 0) {
            log.info("[ImpactAnalysis] 受影响入口里有 {} 个所属的类在当前源码里已不存在，已过滤: {}", staleEntries, missing);
        }
        List<ImpactResult.CallChainEdge> freshEdges = edges.stream()
                .filter(e -> !missing.contains(outerName(orDefault(callerClass(e), ""))))
                .toList();
        List<String> entryExamples = entries.stream()
                .filter(ep -> ep.getClassName() != null && missing.contains(ep.getClassName().strip()))
                .limit(GraphFreshness.MAX_STALE_EXAMPLES)
                .map(ImpactAnalysisService::entryLabel)
                .toList();
        List<String> classExamples = check.missing().stream().limit(GraphFreshness.MAX_STALE_EXAMPLES).toList();
        // 没接入图库时图谱那一半写「读不到」，但过滤掉几个、举例是什么照常写
        ProjectFactsScanner.Freshness freshness = wired
                ? graphFreshness.freshness(projectPath, true, check.missingCount(), classExamples)
                : GraphFreshness.withoutCheckpoint(projectPath, true, check.missingCount(), classExamples);
        return new StaleFilter(fresh, freshEdges, freshness, staleEntries, entryExamples, classExamples, missing);
    }

    /** 嵌套类 {@code Outer$Inner} / {@code Outer$1} 的外层类名；顶层类原样返回。 */
    static String outerName(String className) {
        int dollar = className.indexOf('$');
        return dollar > 0 ? className.substring(0, dollar) : className;
    }

    /** 入口的人话标签：{@code 类.方法}，HTTP 入口再带 {@code 动词 路径}。 */
    static String entryLabel(ImpactResult.AffectedEntryPoint ep) {
        StringBuilder sb = new StringBuilder(simpleName(ep.getClassName())).append('.').append(orDefault(ep.getMethodName(), "?"));
        if (isHttp(ep) && ep.getUrlPattern() != null) {
            sb.append(" (").append(orDefault(ep.getHttpMethod(), "")).append(' ').append(ep.getUrlPattern()).append(')');
        }
        return sb.toString();
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String simpleName(String className) {
        if (className == null) {
            return "?";
        }
        int dot = className.lastIndexOf('.');
        return dot >= 0 ? className.substring(dot + 1) : className;
    }

    /**
     * 报告开头（不依赖模型）：数据新鲜度 → 合并冲突结论 → 将被移除的接口 → 已过滤的过期入口。
     * 每条只在没有对应情况时省略「过滤」那一行。
     */
    static List<String> reportHeader(ImpactResult r) {
        List<String> lines = new ArrayList<>();
        lines.add("数据新鲜度：" + orDefault(r.getFreshnessSummary(), GraphFreshness.unknown(false).summary()));
        DiffResult.MergeConflict conflict = r.getMergeConflict();
        lines.add("合并冲突：" + (conflict == null ? "没有判定（这次分析没有做冲突判定）"
                : orDefault(conflict.getSummary(), conflict.getStatus())));
        if (r.getRemovedEntryCount() > 0 && r.getRemovedEntryPoints() != null) {
            List<String> distinct = r.getRemovedEntryPoints().stream()
                    .map(ImpactResult.AffectedEntryPoint::getClassName)
                    .filter(Objects::nonNull).distinct().toList();
            List<String> shown = distinct.stream().limit(GraphFreshness.MAX_STALE_EXAMPLES).toList();
            lines.add("将被移除的接口：" + r.getRemovedEntryCount() + " 个（所属的类或入口方法被这次合并删除，涉及："
                    + String.join("、", shown) + (distinct.size() > shown.size() ? " 等" : "") + "）。"
                    + ImpactResult.REMOVED_ENTRY_NOTE);
        } else {
            lines.add("将被移除的接口：0 个（这次合并没有删除带入口的类或入口方法）");
        }
        if (r.getStaleEntryPointsFiltered() > 0) {
            List<String> classes = r.getStaleClassExamples() == null ? List.of() : r.getStaleClassExamples();
            List<String> entries = r.getStaleEntryPointExamples() == null ? List.of() : r.getStaleEntryPointExamples();
            lines.add("图谱过期：图谱里有 " + classes.size() + " 个类在源码里已经不存在，"
                    + r.getStaleEntryPointsFiltered() + " 个受影响入口因此被过滤，没有为它们生成回归用例（举例："
                    + String.join("、", entries) + "）");
        }
        return lines;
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

    private static String filePathToClassName(String filePath) {
        String normalized = filePath.replace('\\', '/');
        int srcIdx = normalized.indexOf("src/main/java/");
        if (srcIdx >= 0) {
            String relative = normalized.substring(srcIdx + "src/main/java/".length());
            return relative.replace(".java", "").replace('/', '.');
        }
        int ktIdx = normalized.indexOf("src/main/kotlin/");
        if (ktIdx >= 0) {
            String relative = normalized.substring(ktIdx + "src/main/kotlin/".length());
            return relative.replace(".kt", "").replace('/', '.');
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
                               int crossServiceEntries, String hitlFeedback,
                               List<ImpactResult.AffectedEntryPoint> removedEntryPoints, StaleFilter stale) {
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
        // 下面三段是确定性结论（F09 / F11），模型归纳业务影响时要以此为准
        if (diffResult.getMergeConflict() != null) {
            sb.append("\n合并冲突判定（已用 git 三方合并算过，以此为准）：")
                    .append(diffResult.getMergeConflict().getSummary()).append('\n');
        }
        if (removedEntryPoints != null && !removedEntryPoints.isEmpty()) {
            sb.append(String.format("%n将被移除的接口 %d 个：它们的类被这次合并删掉了，合并后不复存在，不是回归对象；%n",
                    removedEntryPoints.size()));
        }
        if (stale != null && stale.staleEntries() > 0) {
            sb.append(String.format("%n注意：图谱是过期的（%s）。有 %d 个入口所属的类在当前源码里已经不存在，已从下面的清单里去掉；%n",
                    stale.freshness().summary(), stale.staleEntries()));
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
