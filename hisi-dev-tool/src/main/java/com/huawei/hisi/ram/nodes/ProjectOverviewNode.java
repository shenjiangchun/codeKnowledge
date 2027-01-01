package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import com.huawei.hisi.neo4j.model.GenerationCheckpointNode;
import com.huawei.hisi.neo4j.repository.Neo4jGenerationCheckpointRepository;
import com.huawei.hisi.ram.kg.KgMcpClient;
import com.huawei.hisi.ram.kg.SourceFreshness;
import com.huawei.hisi.ram.kg.dto.CallTreeNode;
import com.huawei.hisi.ram.kg.dto.Entry;
import com.huawei.hisi.ram.kg.dto.Seed;
import com.huawei.hisi.workflow.DagNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import com.huawei.hisi.v8.V8Identity;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Project Status Analysis Node (项目现状分析).
 *
 * <p>Collects KG data for a project and generates a comprehensive overview report
 * for new employees to quickly understand the project structure, core call chains,
 * and technology stack.</p>
 *
 * <p>2026-12-14 真机实测的两处失真，现在先做确定性处理再交给模型：图里的入口有 18% 属于已删除的类
 * （按源码过滤并计数）；包体量、控制器依赖全靠模型归纳，把最小的包排成第一优先级
 * （先扫源码，结果作为「确定性扫描结果（以此为准）」写进提示词）。</p>
 */
@Slf4j
@Component
public class ProjectOverviewNode implements DagNode {

    private static final String SCHEMA_NAME = "project_overview.output";

    /** 提示词与输出里最多列几个已不存在的类作例子。 */
    static final int MAX_STALE_EXAMPLES = 8;

    /**
     * 核心入口调用链最多展开几个入口。每棵树都是逐层查库展开的，这个数直接决定耗时。
     * 2026-12-20 最终轮：以前只从关键词检索到的方法展开，没有问题时用的是固定关键词，
     * 业务上最核心的接口（预订）一条都取不到。
     */
    static final int MAX_ENTRY_CHAINS = 6;
    /** 调用树最多往下列几层、每个节点最多列几个子节点、整棵树最多写几行（提示词和报告共用一份预算）。 */
    static final int CHAIN_DEPTH = 3;
    static final int CHAIN_CHILDREN = 4;
    static final int CHAIN_MAX_LINES = 24;

    private final KgMcpClient kgClient;
    private final ProjectOverviewLlmClient llmClient;
    /** 图库记的构建时间与提交；没有这个 bean（或者图库连不上）时新鲜度里如实写读不到。 */
    private final ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider;

    public ProjectOverviewNode(KgMcpClient kgClient,
                               ProjectOverviewLlmClient llmClient,
                               ObjectProvider<Neo4jGenerationCheckpointRepository> checkpointProvider) {
        this.kgClient = kgClient;
        this.llmClient = llmClient;
        this.checkpointProvider = checkpointProvider;
    }

    @Override
    public String name() {
        return "project_overview";
    }

    @Override
    public String agentId() {
        return "project-overview-v1";
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> input) {
        if (input == null) {
            throw new IllegalArgumentException("ProjectOverviewNode input must not be null");
        }

        // Support both projectPath (String, legacy) and projectPaths (List, multi-project)
        List<String> projectPaths = extractProjectPaths(input);
        if (projectPaths.isEmpty()) {
            throw new IllegalArgumentException("projectPath or projectPaths is required");
        }
        String primaryPath = projectPaths.get(0);

        String mode = (String) input.getOrDefault("mode", "quick");
        String question = (String) input.getOrDefault("question", "");

        log.info("[RAM][ProjectOverviewNode] execute projectPaths={} mode={} question={}", projectPaths, mode, question);

        // Step 1: Collect KG data (customized by question if provided)
        ProjectOverviewContext context = collectKgData(projectPaths, question);

        // Step 1.5: 确定性扫描 + 图谱新鲜度；图谱里已不存在的类从入口清单里过滤掉
        // 多仓：逐个仓库扫描并按入口所属仓库过滤，不能拿主仓源码去判定其它仓库的类是否已删除
        List<RepoScan> repoScans = scanRepos(projectPaths, context);
        ProjectFactsScanner.Freshness freshness = repoScans.size() <= 1
                ? (repoScans.isEmpty() ? singleEmptyFreshness(primaryPath) : repoScans.get(0).freshness())
                : aggregateFreshness(repoScans);
        boolean multiRepo = repoScans.size() > 1;

        // Step 1.6: 核心入口调用链按入口重要度取样——放在过滤之后，已不存在的类不占名额
        collectEntryChains(context);

        // Step 2: Generate report via LLM (with question for customized prompt)；驳回意见（F6）一并带进去
        Map<String, Object> report = llmClient.generate(context, primaryPath, question, input);

        // Normalize output
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("project_path", primaryPath);
        output.put("project_paths", projectPaths);
        output.put("mode", mode);
        output.put("question", question);
        output.put("entry_points_summary", report.getOrDefault("entry_points_summary", ""));
        output.put("entry_points", context.entryPoints);
        output.put("core_call_chains", report.getOrDefault("core_call_chains", List.of()));
        output.put("modules_analysis", report.getOrDefault("modules_analysis", ""));
        output.put("tech_stack", report.getOrDefault("tech_stack", Map.of()));
        output.put("recommendations", report.getOrDefault("recommendations", List.of()));
        // 新鲜度与确定性扫描的结论写在报告最前面，不依赖模型；核心入口调用链是图谱直接展开的，同样不经过模型
        String preambleText = multiRepo ? multiPreamble(repoScans) : preamble(freshness);
        output.put("markdown_report", preambleText + entryChainsSection(context.entryChains)
                + report.getOrDefault("markdown_report", ""));
        output.put("entry_chains", context.entryChains.stream()
                .map(c -> Map.of("label", c.label(), "className", String.valueOf(c.tree().className()),
                        "methodName", String.valueOf(c.tree().methodName()), "size", c.size()))
                .toList());
        output.put("freshness", multiRepo ? multiFreshnessToMap(repoScans) : freshnessToMap(freshness));
        output.put("stale_entry_points_filtered", multiRepo
                ? repoScans.stream().mapToInt(s -> s.freshness().staleClasses()).sum()
                : freshness.staleClasses());
        output.put("stale_entry_examples", multiRepo ? multiStaleExamples(repoScans) : freshness.staleExamples());
        output.put("deterministic_scan", factsToMap(multiRepo ? mergedFacts(repoScans) : freshness.facts()));
        output.put("repos", repoScans.stream().map(s -> Map.of(
                "projectPath", s.projectPath(),
                "label", s.label(),
                "staleClasses", s.freshness().staleClasses(),
                "sourceScanApplicable", s.freshness().scanApplicable(),
                "sourceFiles", s.facts().sourceFiles())).toList());
        output.put("success", true);

        return output;
    }

    /** 多仓扫描按仓库逐个做确定性扫描/新鲜度/入口过滤；单个仓库时保持原有输出与语义完全一致。 */
    List<RepoScan> scanRepos(List<String> projectPaths, ProjectOverviewContext ctx) {
        if (ctx.entryPoints == null) {
            ctx.entryPoints = List.of();
        }
        boolean multi = projectPaths.size() > 1;
        Map<String, ProjectFactsScanner.ProjectFacts> factsByPath = new LinkedHashMap<>();
        List<RepoScan> scans = new ArrayList<>();
        Map<String, Set<String>> missingByPath = new LinkedHashMap<>();
        Map<String, Boolean> applicableByPath = new LinkedHashMap<>();
        for (String path : projectPaths) {
            ProjectFactsScanner.ProjectFacts facts;
            try {
                facts = ProjectFactsScanner.scan(V8Identity.javaPath(path));
            } catch (RuntimeException e) {
                log.warn("[RAM][ProjectOverviewNode] 源码扫描失败，跳过确定性扫描 path={}: {}", path, e.getMessage());
                facts = ProjectFactsScanner.EMPTY;
            }
            factsByPath.put(path, facts);
            applicableByPath.put(path, !facts.isEmpty());
            List<Entry> entries = multi
                    ? ctx.entryPoints.stream().filter(e -> path.equals(e.projectPath())).toList()
                    : ctx.entryPoints;
            List<String> classNames = entries.stream()
                    .map(Entry::className)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            SourceFreshness.Result check = !facts.isEmpty()
                    ? SourceFreshness.check(facts.index(), classNames)
                    : new SourceFreshness.Result(List.of(), List.of());
            Set<String> missing = new LinkedHashSet<>(check.missing());
            missingByPath.put(path, missing);
            List<String> examples = check.missing().stream().limit(MAX_STALE_EXAMPLES).toList();
            GenerationCheckpointNode graph = graphCheckpoint(path);
            ProjectFactsScanner.Freshness freshness = new ProjectFactsScanner.Freshness(
                    facts,
                    graph == null ? null : graph.getLastCommit(),
                    graph == null ? null : graph.getLastBranch(),
                    graph == null ? null : graph.getGeneratedAt(),
                    facts.gitHead(), check.missingCount(), examples, !facts.isEmpty());
            scans.add(new RepoScan(path, V8Identity.labelOfScope(path), facts, freshness));
        }
        // 过滤入口：多仓时每个入口只按自己所属仓库的源码判断；未带 projectPath 的保守保留
        int entryCountBefore = ctx.entryPoints.size();
        ctx.entryPoints = ctx.entryPoints.stream().filter(e -> {
            if (!multi) {
                Set<String> missing = missingByPath.getOrDefault(projectPaths.get(0), Set.of());
                return e.className() == null || !missing.contains(e.className());
            }
            String owner = e.projectPath();
            if (owner == null || !missingByPath.containsKey(owner)) {
                return true;
            }
            if (!Boolean.TRUE.equals(applicableByPath.get(owner))) {
                return true;
            }
            return e.className() == null || !missingByPath.getOrDefault(owner, Set.of()).contains(e.className());
        }).toList();
        if (multi) {
            for (RepoScan scan : scans) {
                Set<String> missing = missingByPath.getOrDefault(scan.projectPath(), Set.of());
                if (!missing.isEmpty()) {
                    log.info("[RAM][ProjectOverviewNode] 仓库 {} 图谱入口所属类在源码里已不存在，已过滤: {}",
                            scan.label(), missing);
                }
            }
        } else if (!scans.isEmpty()) {
            Set<String> missing = missingByPath.getOrDefault(projectPaths.get(0), Set.of());
            int staleEntries = entryCountBefore - ctx.entryPoints.size();
            if (!missing.isEmpty()) {
                log.info("[RAM][ProjectOverviewNode] 图谱入口里有 {} 个所属的类在源码里已不存在，已过滤: {}",
                        staleEntries, missing);
            }
        }
        ctx.repoScans = scans;
        ctx.facts = scans.size() <= 1 ? (scans.isEmpty() ? ProjectFactsScanner.EMPTY : scans.get(0).facts())
                : mergedFacts(scans);
        ctx.freshness = scans.size() <= 1 ? (scans.isEmpty() ? singleEmptyFreshness(projectPaths.get(0)) : scans.get(0).freshness())
                : aggregateFreshness(scans);
        return scans;
    }

    /**
     * 确定性扫描仓库、按源码过滤图谱里已不存在的入口类，并对照图库记的构建时间与提交。
     * 扫描不了（目录不可读、不是 Java / Kotlin 仓库）时不过滤，如实写「扫描不适用」。
     */
    ProjectFactsScanner.Freshness refresh(String projectPath, ProjectOverviewContext ctx) {
        scanRepos(List.of(projectPath), ctx);
        return ctx.freshness;
    }

    private ProjectFactsScanner.Freshness singleEmptyFreshness(String projectPath) {
        GenerationCheckpointNode graph = graphCheckpoint(projectPath);
        return new ProjectFactsScanner.Freshness(ProjectFactsScanner.EMPTY,
                graph == null ? null : graph.getLastCommit(),
                graph == null ? null : graph.getLastBranch(),
                graph == null ? null : graph.getGeneratedAt(),
                null, 0, List.of(), false);
    }

    private static ProjectFactsScanner.ProjectFacts mergedFacts(List<RepoScan> scans) {
        if (scans == null || scans.isEmpty()) {
            return ProjectFactsScanner.EMPTY;
        }
        if (scans.size() == 1) {
            return scans.get(0).facts();
        }
        int sourceFiles = 0, kotlinFiles = 0, testFiles = 0;
        long sourceLines = 0, testLines = 0;
        List<ProjectFactsScanner.InfraHolder> holders = new ArrayList<>();
        List<ProjectFactsScanner.PackageStat> packages = new ArrayList<>();
        List<ProjectFactsScanner.ClassStat> largest = new ArrayList<>();
        ProjectFactsScanner.GitHead head = null;
        for (RepoScan scan : scans) {
            ProjectFactsScanner.ProjectFacts f = scan.facts();
            if (f == null) {
                continue;
            }
            sourceFiles += f.sourceFiles();
            kotlinFiles += f.kotlinFiles();
            sourceLines += f.sourceLines();
            testFiles += f.testFiles();
            testLines += f.testLines();
            if (head == null && f.gitHead() != null) {
                head = f.gitHead();
            }
            for (ProjectFactsScanner.InfraHolder h : f.controllersHoldingInfra()) {
                holders.add(new ProjectFactsScanner.InfraHolder(h.className(), scan.label() + " :: " + h.file(), h.holds()));
            }
            for (ProjectFactsScanner.PackageStat p : f.packages()) {
                packages.add(new ProjectFactsScanner.PackageStat(scan.label() + " :: " + p.module(), p.pkg(), p.files(), p.lines()));
            }
            for (ProjectFactsScanner.ClassStat c : f.largestClasses()) {
                largest.add(new ProjectFactsScanner.ClassStat(c.className(), scan.label() + " :: " + c.file(), c.lines()));
            }
        }
        packages.sort((a, b) -> Long.compare(b.lines(), a.lines()));
        largest.sort((a, b) -> Long.compare(b.lines(), a.lines()));
        return new ProjectFactsScanner.ProjectFacts(
                sourceFiles, kotlinFiles, sourceLines,
                holders.stream().limit(ProjectFactsScanner.MAX_INFRA_HOLDERS).toList(),
                packages.stream().limit(ProjectFactsScanner.MAX_PACKAGES).toList(),
                largest.stream().limit(ProjectFactsScanner.MAX_LARGEST_CLASSES).toList(),
                head,
                SourceFreshness.index(null), testFiles, testLines);
    }

    private static ProjectFactsScanner.Freshness aggregateFreshness(List<RepoScan> scans) {
        if (scans.size() == 1) {
            return scans.get(0).freshness();
        }
        int stale = scans.stream().mapToInt(s -> s.freshness().staleClasses()).sum();
        List<String> examples = multiStaleExamples(scans);
        boolean applicable = scans.stream().anyMatch(s -> s.freshness().scanApplicable());
        ProjectFactsScanner.Freshness first = scans.isEmpty() ? null : scans.get(0).freshness();
        return new ProjectFactsScanner.Freshness(
                mergedFacts(scans),
                first == null ? null : first.graphCommit(),
                first == null ? null : first.graphBranch(),
                first == null ? null : first.graphGeneratedAt(),
                first == null ? null : first.codeHead(),
                stale, examples, applicable);
    }

    private static List<String> multiStaleExamples(List<RepoScan> scans) {
        List<String> examples = new ArrayList<>();
        for (RepoScan scan : scans) {
            for (String ex : scan.freshness().staleExamples()) {
                if (examples.size() >= MAX_STALE_EXAMPLES) {
                    return examples;
                }
                examples.add(scan.label() + ":" + ex);
            }
        }
        return examples;
    }

    static String multiPreamble(List<RepoScan> scans) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **数据新鲜度（多仓 ").append(scans.size()).append(" 个仓库）**：\n");
        for (RepoScan scan : scans) {
            sb.append("> - **").append(scan.label()).append("**（").append(scan.projectPath()).append("）：")
                    .append(scan.freshness().summary()).append("\n");
        }
        ProjectFactsScanner.ProjectFacts merged = mergedFacts(scans);
        if (merged != null && !merged.isEmpty()) {
            sb.append("\n> **确定性扫描（多仓合计）**：主源码 ").append(merged.sourceFiles()).append(" 个文件、")
                    .append(merged.sourceLines()).append(" 行；")
                    .append(merged.testFiles() == 0 ? "没扫到测试源码" : "测试源码 " + merged.testFiles() + " 个文件、"
                            + merged.testLines() + " 行")
                    .append("；直接持有仓库 / Mapper / EntityManager / 数据库驱动的控制器 ")
                    .append(merged.controllersHoldingInfra().size()).append(" 个。\n");
        }
        return sb.append("\n---\n\n").toString();
    }

    private static Map<String, Object> multiFreshnessToMap(List<RepoScan> scans) {
        Map<String, Object> out = new LinkedHashMap<>();
        StringBuilder summary = new StringBuilder("多仓（").append(scans.size()).append(" 个仓库）：");
        for (int i = 0; i < scans.size(); i++) {
            RepoScan scan = scans.get(i);
            summary.append(i == 0 ? "" : "；").append(scan.label()).append("：").append(scan.freshness().summary());
        }
        out.put("summary", summary.toString());
        ProjectFactsScanner.Freshness first = scans.isEmpty() ? null : scans.get(0).freshness();
        out.put("graph_commit", first == null ? null : first.graphCommit());
        out.put("graph_branch", first == null ? null : first.graphBranch());
        out.put("graph_generated_at", first == null || first.graphGeneratedAt() == null ? null : first.graphGeneratedAt().toString());
        out.put("code_commit", first == null || first.codeHead() == null ? null : first.codeHead().commit());
        out.put("code_commit_time", first == null || first.codeHead() == null || first.codeHead().commitTime() == null
                ? null : ProjectFactsScanner.formatTime(first.codeHead().commitTime()));
        out.put("stale_classes", scans.stream().mapToInt(s -> s.freshness().staleClasses()).sum());
        out.put("stale_examples", multiStaleExamples(scans));
        out.put("source_scan_applicable", scans.stream().anyMatch(s -> s.freshness().scanApplicable()));
        out.put("repos", scans.stream().map(s -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("projectPath", s.projectPath());
            row.put("label", s.label());
            row.put("summary", s.freshness().summary());
            row.put("stale_classes", s.freshness().staleClasses());
            row.put("source_scan_applicable", s.freshness().scanApplicable());
            row.put("code_commit", s.freshness().codeHead() == null ? null : s.freshness().codeHead().commit());
            row.put("graph_commit", s.freshness().graphCommit());
            return row;
        }).toList());
        return out;
    }

    record RepoScan(String projectPath, String label, ProjectFactsScanner.ProjectFacts facts,
                    ProjectFactsScanner.Freshness freshness) {
    }

    /** 图库记下的这个项目的构建提交与时间；读不到时为 null。 */
    private GenerationCheckpointNode graphCheckpoint(String projectPath) {
        try {
            Neo4jGenerationCheckpointRepository repo = checkpointProvider == null ? null : checkpointProvider.getIfAvailable();
            if (repo == null) {
                return null;
            }
            return repo.findByProjectPath(ProjectPathResolver.normalize(projectPath)).orElse(null);
        } catch (RuntimeException e) {
            log.warn("[RAM][ProjectOverviewNode] 读图谱构建时间失败: {}", e.getMessage());
            return null;
        }
    }

    /** 报告开头的新鲜度与确定性扫描结论（不依赖模型）。 */
    static String preamble(ProjectFactsScanner.Freshness freshness) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **数据新鲜度**：").append(freshness.summary()).append("\n");
        ProjectFactsScanner.ProjectFacts facts = freshness.facts();
        if (facts != null && !facts.isEmpty()) {
            sb.append("\n> **确定性扫描**：主源码 ").append(facts.sourceFiles()).append(" 个文件、")
                    .append(facts.sourceLines()).append(" 行；")
                    .append(facts.testFiles() == 0 ? "没扫到测试源码" : "测试源码 " + facts.testFiles() + " 个文件、"
                            + facts.testLines() + " 行")
                    .append("；直接持有仓库 / Mapper / EntityManager / 数据库驱动的控制器 ")
                    .append(facts.controllersHoldingInfra().size()).append(" 个");
            if (!facts.controllersHoldingInfra().isEmpty()) {
                sb.append("（").append(facts.controllersHoldingInfra().stream()
                                .map(h -> shortName(h.className()) + "[" + String.join(", ", h.holds()) + "]")
                                .limit(ProjectFactsScanner.MAX_INFRA_HOLDERS)
                                .reduce((a, b) -> a + "、" + b).orElse(""))
                        .append("）");
            }
            sb.append("。\n");
        }
        return sb.append("\n---\n\n").toString();
    }

    private static String shortName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    private static Map<String, Object> freshnessToMap(ProjectFactsScanner.Freshness f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", f.summary());
        out.put("graph_commit", f.graphCommit());
        out.put("graph_branch", f.graphBranch());
        out.put("graph_generated_at", f.graphGeneratedAt() == null ? null : f.graphGeneratedAt().toString());
        out.put("code_commit", f.codeHead() == null ? null : f.codeHead().commit());
        out.put("code_commit_time", f.codeHead() == null || f.codeHead().commitTime() == null
                ? null : ProjectFactsScanner.formatTime(f.codeHead().commitTime()));
        out.put("stale_classes", f.staleClasses());
        out.put("stale_examples", f.staleExamples());
        out.put("source_scan_applicable", f.scanApplicable());
        return out;
    }

    /** 确定性扫描里用得到的几份清单，放进输出供页面与导出使用。 */
    private static Map<String, Object> factsToMap(ProjectFactsScanner.ProjectFacts facts) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (facts == null) {
            return out;
        }
        out.put("source_files", facts.sourceFiles());
        out.put("kotlin_files", facts.kotlinFiles());
        out.put("source_lines", facts.sourceLines());
        out.put("test_files", facts.testFiles());
        out.put("test_lines", facts.testLines());
        out.put("controllers_holding_infra", facts.controllersHoldingInfra().stream()
                .map(h -> Map.of("className", h.className(), "file", h.file(), "holds", h.holds()))
                .toList());
        out.put("packages", facts.packages().stream()
                .map(p -> Map.of("module", p.module(), "package", p.pkg(), "files", p.files(), "lines", p.lines()))
                .toList());
        out.put("largest_classes", facts.largestClasses().stream()
                .map(c -> Map.of("className", c.className(), "file", c.file(), "lines", c.lines()))
                .toList());
        return out;
    }

    private ProjectOverviewContext collectKgData(List<String> projectPaths, String question) {
        ProjectOverviewContext ctx = new ProjectOverviewContext();
        ctx.projectPaths = projectPaths;
        ctx.question = question;

        // 1. Entry points
        try {
            ctx.entryPoints = kgClient.entryPoints(projectPaths, "ALL");
            log.info("[RAM][ProjectOverviewNode] entryPoints: {} found", ctx.entryPoints.size());
        } catch (Exception e) {
            log.warn("[RAM][ProjectOverviewNode] entryPoints failed: {}", e.getMessage());
            ctx.entryPoints = List.of();
        }

        // 2. Bridge stats
        try {
            ctx.bridgeStats = kgClient.bridgeStats(projectPaths);
            log.info("[RAM][ProjectOverviewNode] bridgeStats: totalBridges={}, feign={}, mq={}",
                    ctx.bridgeStats.getTotalBridges(),
                    ctx.bridgeStats.getFeignCallCount(),
                    ctx.bridgeStats.getMqCallCount());
        } catch (Exception e) {
            log.warn("[RAM][ProjectOverviewNode] bridgeStats failed: {}", e.getMessage());
            ctx.bridgeStats = BridgeStats.builder().build();
        }

        // 3. Hybrid search with keyword extraction
        List<String> searchKeywords;
        if (!question.isBlank()) {
            searchKeywords = llmClient.extractKeywords(question);
            log.info("[RAM][ProjectOverviewNode] extracted {} keywords from question", searchKeywords.size());
        } else {
            searchKeywords = List.of("main handler process service");
        }

        java.util.Set<String> seenNodeIds = new java.util.HashSet<>();
        java.util.List<Seed> allMethods = new java.util.ArrayList<>();
        for (String keyword : searchKeywords) {
            try {
                // 先类检索定位业务类
                List<Seed> classSeeds = kgClient.classSearch(keyword, projectPaths, 10);
                if (classSeeds.isEmpty()) {
                    // 类检索空 → 回退方法检索
                    log.debug("[RAM][ProjectOverviewNode] classSearch 空，回退 hybridSearch: keyword='{}'", keyword);
                    List<Seed> found = kgClient.hybridSearch(keyword, projectPaths, 10);
                    for (Seed s : found) {
                        if (!seenNodeIds.contains(s.nodeId())) {
                            seenNodeIds.add(s.nodeId());
                            allMethods.add(s);
                        }
                    }
                } else {
                    // 类检索命中 → 每个类取入度最高的代表方法
                    for (Seed cls : classSeeds) {
                        List<Seed> reps = kgClient.representativeMethod(cls.nodeId(), projectPaths, 1);
                        for (Seed rep : reps) {
                            if (!seenNodeIds.contains(rep.nodeId())) {
                                seenNodeIds.add(rep.nodeId());
                                allMethods.add(rep);
                            }
                        }
                    }
                }
                log.debug("[RAM][ProjectOverviewNode] keyword '{}' found {} methods", keyword, allMethods.size());
            } catch (Exception e) {
                log.debug("[RAM][ProjectOverviewNode] search for '{}' failed: {}", keyword, e.getMessage());
            }
        }
        ctx.coreMethods = allMethods.stream().limit(20).toList();
        log.info("[RAM][ProjectOverviewNode] coreMethods: {} unique methods from {} keywords",
                ctx.coreMethods.size(), searchKeywords.size());

        // 4. Callees tree for top methods (up to 5)
        ctx.callChains = new ArrayList<>();
        for (Seed seed : ctx.coreMethods.stream().limit(5).toList()) {
            try {
                CallTreeNode tree = extractCalleesTree(seed, projectPaths);
                if (tree != null && tree.children() != null && !tree.children().isEmpty()) {
                    ctx.callChains.add(tree);
                }
            } catch (Exception e) {
                log.debug("[RAM][ProjectOverviewNode] calleesTree failed for {}: {}", seed.nodeId(), e.getMessage());
            }
        }
        log.info("[RAM][ProjectOverviewNode] callChains collected: {} trees", ctx.callChains.size());

        // 5. Root entries for key entry points (up to 8)
        ctx.rootEntries = new ArrayList<>();
        for (Entry entry : ctx.entryPoints.stream().limit(8).toList()) {
            try {
                List<String> entryPaths = entry.projectPath() != null && !entry.projectPath().isBlank()
                        ? List.of(entry.projectPath()) : projectPaths;
                List<Entry> roots = kgClient.rootEntries(entry.className(), entry.methodName(), entryPaths);
                ctx.rootEntries.addAll(roots);
            } catch (Exception e) {
                log.debug("[RAM][ProjectOverviewNode] rootEntries failed for {}: {}", entry.nodeId(), e.getMessage());
            }
        }
        log.info("[RAM][ProjectOverviewNode] rootEntries collected: {} entries", ctx.rootEntries.size());

        return ctx;
    }

    private CallTreeNode extractCalleesTree(Seed seed, List<String> projectPaths) {
        if (seed.nodeId() == null || seed.nodeId().isBlank()) return null;

        String[] parts = seed.nodeId().split(":");
        if (parts.length < 2) return null;

        String classMethod = parts[parts.length - 1];
        int lastDot = classMethod.lastIndexOf('.');
        int secondLastDot = classMethod.lastIndexOf('.', lastDot - 1);
        if (secondLastDot < 0 || lastDot < 0) return null;

        String className = classMethod.substring(0, secondLastDot);
        String methodName = classMethod.substring(secondLastDot + 1, lastDot);

        String nodeScope = scopeOfNodeId(seed.nodeId(), projectPaths);
        List<String> treePaths = nodeScope != null ? List.of(nodeScope) : projectPaths;
        return kgClient.calleesTree(className, methodName, treePaths, 3);
    }

    /** 从 nodeId 解析所属作用域（id 模式 repo_xxx:...；path 模式匹配已知路径前缀）。 */
    private static String scopeOfNodeId(String nodeId, List<String> projectPaths) {
        if (nodeId == null || nodeId.isBlank()) {
            return null;
        }
        if (nodeId.startsWith("repo_")) {
            int colon = nodeId.indexOf(':');
            return colon > 0 ? nodeId.substring(0, colon) : null;
        }
        if (projectPaths != null) {
            for (String p : projectPaths) {
                if (p != null && !p.isBlank() && nodeId.startsWith(p + ":")) {
                    return p;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> extractProjectPaths(Map<String, Object> input) {
        Object multi = input.get("projectPaths");
        if (multi instanceof List<?> list) {
            return list.stream().filter(o -> o instanceof String).map(o -> (String) o).toList();
        }
        Object single = input.get("projectPath");
        if (single instanceof String s && !s.isBlank()) {
            return List.of(s);
        }
        return List.of();
    }

    static class ProjectOverviewContext {
        List<String> projectPaths;
        String question;
        List<Entry> entryPoints;
        BridgeStats bridgeStats;
        List<Seed> coreMethods;
        List<CallTreeNode> callChains;
        /** 按入口重要度取样的核心入口调用链（源码过滤之后才取样）；没有可展开的入口时为空。 */
        List<EntryChain> entryChains = new ArrayList<>();
        List<Entry> rootEntries;
        /** 确定性扫描的结果与图谱新鲜度说明，拼提示词时作为「以此为准」的事实；没扫过时为 null。 */
        ProjectFactsScanner.ProjectFacts facts;
        ProjectFactsScanner.Freshness freshness;
        /** 多仓时每个仓库各自的确定性扫描与新鲜度；单仓时长度为 0 或 1（由 facts/freshness 兼容旧字段）。 */
        List<RepoScan> repoScans = new ArrayList<>();
    }

    /**
     * 一条核心入口调用链：入口是哪个接口（{@code POST /api/bookings}）加上它在图谱里的下游调用树。
     *
     * @param label 入口标签；HTTP 入口是「动词 路径（类#方法）」，其它入口是「类型 类#方法」
     */
    record EntryChain(String label, CallTreeNode tree) {
        /** 这棵树一共几个节点（含根）。 */
        int size() {
            return treeSize(tree);
        }
    }

    /**
     * 核心入口调用链按入口重要度取样。关键词检索只认得出名字里带关键词的方法，
     * 业务上最核心的接口（预订、下单）反而取不到；这里直接从入口出发展开调用树，
     * 每棵树原样进报告，模型只负责解释。
     */
    void collectEntryChains(ProjectOverviewContext ctx) {
        ctx.entryChains = new ArrayList<>();
        if (ctx.entryPoints == null || ctx.entryPoints.isEmpty()) {
            return;
        }
        // 关键词那边已经展开过的根节点不重复取
        Set<String> roots = new LinkedHashSet<>();
        if (ctx.callChains != null) {
            for (CallTreeNode tree : ctx.callChains) {
                if (tree.className() != null && tree.methodName() != null) {
                    roots.add(tree.className() + "#" + tree.methodName());
                }
            }
        }
        // 按重要度轮着取（先每个入口类出一条、再出第二条），直到名额用完；关键词那边已展开过的根节点不重复取
        for (Entry entry : rankEntries(ctx.entryPoints)) {
            if (ctx.entryChains.size() >= MAX_ENTRY_CHAINS) {
                break;
            }
            if (entry.className() == null || entry.methodName() == null) {
                continue;
            }
            if (!roots.add(entry.className() + "#" + entry.methodName())) {
                continue;
            }
            try {
                List<String> chainPaths = entry.projectPath() != null && !entry.projectPath().isBlank()
                        ? List.of(entry.projectPath()) : ctx.projectPaths;
                CallTreeNode tree = kgClient.calleesTree(entry.className(), entry.methodName(),
                        chainPaths, CHAIN_DEPTH);
                if (tree != null && !tree.children().isEmpty()) {
                    ctx.entryChains.add(new EntryChain(entryLabel(entry), tree));
                }
            } catch (Exception e) {
                log.debug("[RAM][ProjectOverviewNode] entry calleesTree failed for {}: {}",
                        entryLabel(entry), e.getMessage());
            }
        }
        log.info("[RAM][ProjectOverviewNode] entryChains collected: {} of {} entry points",
                ctx.entryChains.size(), ctx.entryPoints.size());
    }

    /**
     * 入口重要度：对外接口在前（HTTP、Python 路由——业务功能从这里进来），其次是消息 / 事件、定时任务、
     * 生命周期；Feign 客户端是调出去的，排在所有类的后面。同一类里入口越多越核心（预订控制器比只有一个
     * 健康检查的类重要）；各类轮流出入口（先每个类出一个、再出第二个），接口最多的类不会把名额占满。
     * 同类同级的保持图谱原顺序。
     */
    static List<Entry> rankEntries(List<Entry> entries) {
        Map<String, List<Entry>> byClass = new LinkedHashMap<>();
        List<Entry> loose = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.className() == null) {
                loose.add(entry);
            } else {
                byClass.computeIfAbsent(entry.className(), k -> new ArrayList<>()).add(entry);
            }
        }
        List<List<Entry>> groups = new ArrayList<>();
        List<List<Entry>> outbound = new ArrayList<>();
        for (List<Entry> group : byClass.values()) {
            (typeRank(group.get(0)) >= 4 ? outbound : groups).add(group);
        }
        groups.sort((a, b) -> {
            int byType = Integer.compare(typeRank(a.get(0)), typeRank(b.get(0)));
            return byType != 0 ? byType : Integer.compare(b.size(), a.size());
        });
        List<Entry> out = new ArrayList<>(entries.size());
        boolean more = true;
        for (int round = 0; more; round++) {
            more = false;
            for (List<Entry> group : groups) {
                if (round < group.size()) {
                    out.add(group.get(round));
                    more = true;
                }
            }
        }
        for (List<Entry> group : outbound) {
            out.addAll(group);
        }
        out.addAll(loose);
        return out;
    }

    private static int typeRank(Entry entry) {
        String type = entry.type() == null ? "" : entry.type().toUpperCase(java.util.Locale.ROOT);
        return switch (type) {
            case "HTTP", "FASTAPI_ROUTE", "FLASK_ROUTE", "DJANGO_VIEW" -> 0;
            case "MQ", "EVENT", "WEBSOCKET", "RPC" -> 1;
            case "SCHEDULED", "CELERY_TASK" -> 2;
            case "FEIGN_CLIENT" -> 4;
            // 类型没见过、但带着 HTTP 动词的，按对外接口算
            default -> entry.httpMethod() != null && !entry.httpMethod().isBlank() ? 0 : 3;
        };
    }

    /** 入口标签：HTTP 入口写「动词 路径」，认不出动词的退回入口键，其它写「类型 类#方法」。 */
    static String entryLabel(Entry entry) {
        String who = simpleName(entry.className()) + "#" + (entry.methodName() != null ? entry.methodName() : "?");
        String verb = entry.httpMethod();
        String path = entry.urlPattern();
        if ((verb == null || verb.isBlank() || path == null || path.isBlank()) && entry.entryKey() != null) {
            // 旧数据的入口点没有拆开的动词 / 路径属性：入口键形如「GET /x」或「svc|GET /x」
            String key = entry.entryKey().substring(entry.entryKey().lastIndexOf('|') + 1).trim();
            int space = key.indexOf(' ');
            if (space > 0) {
                verb = key.substring(0, space);
                path = key.substring(space + 1).trim();
            }
        }
        if (verb != null && !verb.isBlank() && path != null && !path.isBlank()) {
            return verb.toUpperCase(java.util.Locale.ROOT) + " " + path + "（" + who + "）";
        }
        return (entry.type() != null ? entry.type() : "入口") + " " + who;
    }

    /** 报告里的「核心入口调用链」：图谱直接展开的结果，不经过模型，模型漏不掉也编不出。 */
    static String entryChainsSection(List<EntryChain> chains) {
        if (chains == null || chains.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("## 核心入口调用链\n\n");
        sb.append("> 以下 ").append(chains.size()).append(" 条调用链由图谱直接展开、按入口重要度取样，不经过模型归纳。\n\n");
        for (EntryChain chain : chains) {
            sb.append("**").append(chain.label()).append("**\n\n").append(chainLines(chain)).append("\n");
        }
        return sb.append("---\n\n").toString();
    }

    /** 一条调用链的缩进列表（两个空格一级）；超出预算的下游方法只报个数。提示词和报告共用。 */
    static String chainLines(EntryChain chain) {
        StringBuilder sb = new StringBuilder();
        int[] budget = {CHAIN_MAX_LINES};
        int written = renderTree(sb, chain.tree(), 0, budget);
        int total = treeSize(chain.tree());
        if (written < total) {
            sb.append("  - …（另有 ").append(total - written).append(" 个下游方法没有列出）\n");
        }
        return sb.toString();
    }

    private static int renderTree(StringBuilder sb, CallTreeNode node, int depth, int[] budget) {
        if (node == null || depth > CHAIN_DEPTH || budget[0] <= 0) {
            return 0;
        }
        sb.append("  ".repeat(depth)).append("- ").append(simpleName(node.className()))
          .append("#").append(node.methodName() != null ? node.methodName() : "?").append("\n");
        budget[0]--;
        int written = 1;
        for (CallTreeNode child : node.children().stream().limit(CHAIN_CHILDREN).toList()) {
            written += renderTree(sb, child, depth + 1, budget);
        }
        return written;
    }

    static int treeSize(CallTreeNode node) {
        if (node == null) {
            return 0;
        }
        int size = 1;
        for (CallTreeNode child : node.children()) {
            size += treeSize(child);
        }
        return size;
    }

    private static String simpleName(String className) {
        if (className == null) {
            return "?";
        }
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
}
