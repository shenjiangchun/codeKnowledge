package com.huawei.hisi.workbench.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.model.ArchDiagnosisSnapshot;
import com.huawei.hisi.archdiagnosis.repository.ArchDiagnosisSnapshotRepository;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.repository.AppLogConfigRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity;
import com.huawei.hisi.utils.PathUtils;
import com.huawei.hisi.workbench.event.WorkbenchItemsSyncedEvent;
import com.huawei.hisi.workbench.intranet.IntranetSyncService;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把日志分析报告与架构诊断产出聚合成工作台待办。
 *
 * <p>按键 upsert（同一问题多次出现只会更新内容与出现次数），用户的状态决定
 * （IGNORED / DONE / RUNNING / WAITING）不会被同步覆盖。聚合只做读表，
 * 图谱影响面在详情接口按需查询，避免批量同步拖慢。
 *
 * <p><b>陈旧待办（2026-12-20 拍板）：</b>本轮读过的来源范围里没有再出现的未完成待办（NEW / FAILED）
 * 自动转为「已消失」——不计入未完成、保留历史、可恢复，已映射的团队 issue 一并关单并写明理由。
 * 只有「读过且没有」才算消失：没读过的范围（内网平台、没有新鲜深度分析也没读快照的项目）不动；
 * 来源里再次出现的已消失待办自动恢复为待处理；人工恢复过的待办不再自动转走。
 *
 * <p>每轮汇总落库后发布 {@link WorkbenchItemsSyncedEvent}：下游（技术债映射）
 * 据此把新增待办接进团队看板，不必等下一次重启。
 */
@Slf4j
@Service
public class DebtItemSyncService {

    /** 深度分析结果的新鲜窗口：7 天内优先用它，否则退回规则快照。 */
    static final long ARCH_AI_FRESH_SECONDS = 7L * 24 * 3600;
    private static final String ARCH_REACT_NODE = "arch_react_agent";

    private final LogAnalysisRepository logRepository;
    private final AppLogConfigRepository appLogConfigRepository;
    private final ArchDiagnosisSnapshotRepository snapshotRepository;
    private final AgentEventRepository agentEventRepository;
    private final WorkbenchRepository workbenchRepository;
    private final IntranetSyncService intranetSyncService;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    /** 已消失 / 再次出现 → 回写已映射的团队 issue。 */
    private final WorkbenchStatusMirror statusMirror;

    private final boolean syncEnabled;

    public DebtItemSyncService(LogAnalysisRepository logRepository,
                               AppLogConfigRepository appLogConfigRepository,
                               ArchDiagnosisSnapshotRepository snapshotRepository,
                               AgentEventRepository agentEventRepository,
                               WorkbenchRepository workbenchRepository,
                               IntranetSyncService intranetSyncService,
                               ObjectMapper objectMapper,
                               ApplicationEventPublisher eventPublisher,
                               WorkbenchStatusMirror statusMirror,
                               @Value("${workbench.sync.enabled:true}") boolean syncEnabled) {
        this.logRepository = logRepository;
        this.appLogConfigRepository = appLogConfigRepository;
        this.snapshotRepository = snapshotRepository;
        this.agentEventRepository = agentEventRepository;
        this.workbenchRepository = workbenchRepository;
        this.intranetSyncService = intranetSyncService;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.statusMirror = statusMirror;
        this.syncEnabled = syncEnabled;
    }

    @Scheduled(fixedDelayString = "${workbench.sync.interval-ms:600000}", initialDelayString = "15000")
    public void scheduledSync() {
        if (!syncEnabled) {
            return;
        }
        try {
            SyncStats stats = sync();
            if (stats.changed() > 0 || stats.vanished() > 0) {
                log.info("[WorkbenchSync] 同步完成: 日志 {} 条，架构 {} 条，待办表更新 {} 项，已消失 {} 项，恢复 {} 项",
                        stats.logItems(), stats.archItems(), stats.changed(), stats.vanished(), stats.reappeared());
            }
        } catch (Exception e) {
            // 定时任务失败只记录，不打断服务；手动同步接口会返回错误
            log.error("[WorkbenchSync] 定时同步失败", e);
        }
    }

    public record SyncStats(int logItems, int archItems, int intranetItems, int changed, int vanished, int reappeared) {}

    /**
     * 本轮同步实际读过的来源范围。消失判定只在这些范围里做：
     * {@code aiProjects} = 读到了 7 天内最新一次深度分析的项目（不论有没有判定出问题）；
     * {@code ruleProjects} = 回退读了最新规则快照的项目。
     */
    private record Coverage(Set<String> aiProjects, Set<String> ruleProjects) {}

    /** 手动/定时共用：聚合日志、架构与内网平台产出，返回统计。 */
    public SyncStats sync() {
        List<WorkbenchItem> logCandidates = syncLogReports();
        ArchSync arch = syncArchitecture();
        List<WorkbenchItem> candidates = new ArrayList<>(logCandidates);
        candidates.addAll(arch.items());
        candidates.addAll(intranetSyncService.syncIntranet());

        Map<String, WorkbenchItem> existing = new HashMap<>();
        for (WorkbenchItem item : workbenchRepository.listItems()) {
            existing.put(item.getItemKey(), item);
        }
        int created = 0;
        int reappeared = 0;
        Set<String> candidateKeys = new LinkedHashSet<>();
        for (WorkbenchItem item : candidates) {
            candidateKeys.add(item.getItemKey());
            WorkbenchItem prev = existing.get(item.getItemKey());
            if (prev == null) {
                created++;
            }
            workbenchRepository.upsertItem(item);
            // 来源里再次出现：平台自己转走的（已消失）由平台自己恢复，回到待处理
            if (prev != null && WorkbenchItem.STATUS_VANISHED.equals(prev.getStatus())) {
                workbenchRepository.updateStatus(prev.getId(), WorkbenchItem.STATUS_NEW, prev.getCurrentRunId());
                statusMirror.onItemStatusChanged(item.getItemKey(), WorkbenchItem.STATUS_NEW, REAPPEAR_COMMENT);
                reappeared++;
            } else if (prev != null && Boolean.TRUE.equals(prev.getManualKeep())) {
                // 人工保留过的待办重新被来源列出：恢复正常跟踪，下次真的消失时再自动转走
                workbenchRepository.clearManualKeep(prev.getId());
            }
            // 近 7 日趋势 = 每日「新增出现次数」：只在待办首次出现、或累计出现次数较上次
            // 同步有增长时给今天记账（增量），其余同步不动 day 表。此前每轮同步都给所有
            // 待办把今天的累计数盖章一遍，导致所有曲线一模一样。
            int current = item.getOccurrenceCount() == null ? 1 : item.getOccurrenceCount();
            if (prev == null) {
                workbenchRepository.upsertDay(item.getItemKey(), today(), current);
            } else {
                int previous = prev.getOccurrenceCount() == null ? 1 : prev.getOccurrenceCount();
                if (current > previous) {
                    workbenchRepository.upsertDay(item.getItemKey(), today(), current - previous);
                }
            }
        }
        int vanished = closeVanished(existing, candidateKeys, new Coverage(arch.aiProjects(), arch.ruleProjects()));
        if (candidates.isEmpty() && vanished == 0) {
            return new SyncStats(0, 0, 0, 0, 0, 0);
        }

        long logItems = logCandidates.size();
        long intranetItems = candidates.stream().filter(i -> WorkbenchItem.SOURCE_INTRANET.equals(i.getSource())).count();
        long archItems = candidates.size() - logItems - intranetItems;
        log.info("[WorkbenchSync] 候选 {} 条（新增 {}），日志 {} 架构 {} 内网 {}，已消失 {} 恢复 {}",
                candidates.size(), created, logItems, archItems, intranetItems, vanished, reappeared);
        // 落库后通知下游（技术债映射）。它是汇总的「后续动作」：下游失败只记录，
        // 不能让已经落库的汇总被当成失败（定时任务会记一条误导性的错误，手动接口会返回 500）
        try {
            eventPublisher.publishEvent(new WorkbenchItemsSyncedEvent(created));
        } catch (Exception e) {
            log.error("[WorkbenchSync] 汇总后的后续处理失败（技术债映射会在下次汇总或重启时重试）", e);
        }
        return new SyncStats((int) logItems, (int) archItems, (int) intranetItems, created, vanished, reappeared);
    }

    static final String REAPPEAR_COMMENT = "问题在最新一轮来源产出里再次出现，待办恢复为待处理，issue 同步重新打开";

    /**
     * 本轮读过的来源范围里没有再出现的未完成待办（NEW / FAILED）→ 「已消失」。
     * 在处理中的（RUNNING / WAITING）和已是终态的（DONE / IGNORED）不动；人工恢复过的不再自动转走。
     */
    private int closeVanished(Map<String, WorkbenchItem> existing, Set<String> candidateKeys, Coverage coverage) {
        int vanished = 0;
        for (WorkbenchItem item : existing.values()) {
            boolean open = WorkbenchItem.STATUS_NEW.equals(item.getStatus())
                    || WorkbenchItem.STATUS_FAILED.equals(item.getStatus());
            if (!open || candidateKeys.contains(item.getItemKey())
                    || Boolean.TRUE.equals(item.getManualKeep())) {
                continue;
            }
            String reason = vanishReasonOf(item, coverage);
            if (reason == null) {
                continue;
            }
            workbenchRepository.updateStatus(item.getId(), WorkbenchItem.STATUS_VANISHED, item.getCurrentRunId(), reason);
            statusMirror.onItemStatusChanged(item.getItemKey(), WorkbenchItem.STATUS_VANISHED,
                    "待办已消失，自动关单：" + reason + "。问题再次出现时会自动恢复；如果它仍然需要处理，"
                            + "可以在技术债看板恢复这条待办。");
            log.info("[WorkbenchSync] 待办已消失 item={} reason={}", item.getItemKey(), reason);
            vanished++;
        }
        return vanished;
    }

    /**
     * 这条待办的来源在本轮读过的范围里、却没有再出现 → 消失理由；来源本轮没读到则返回 null（不判定）。
     */
    private String vanishReasonOf(WorkbenchItem item, Coverage coverage) {
        String project = item.getProjectPath();
        String source = item.getSource() == null ? "" : item.getSource();
        switch (source) {
            case WorkbenchItem.SOURCE_ARCH_AI -> {
                return coverage.aiProjects().contains(project) ? "最新一轮架构深度分析已不再判定此问题" : null;
            }
            case WorkbenchItem.SOURCE_ARCH_RULE -> {
                if (coverage.ruleProjects().contains(project)) {
                    return "最新健康度快照里已不存在此问题";
                }
                return coverage.aiProjects().contains(project) ? "项目已有更新的架构深度分析，其中没有此问题" : null;
            }
            case WorkbenchItem.SOURCE_LOG -> {
                return logVanishReason(item);
            }
            default -> {
                // 内网平台：适配器失败时只记日志并返回空列表（IntranetPlatformRegistry.pullAll），
                // 分不清「平台没有这个问题」和「没拉到」，不判定
                return null;
            }
        }
    }

    /** 日志待办：报告被删、或重新分析后问题指纹变了，才算消失；报告还在分析中时不动，分析完的下一轮再判定。 */
    private String logVanishReason(WorkbenchItem item) {
        Long reportId = reportIdOf(item);
        if (reportId == null) {
            return null;
        }
        LogAnalysisReportEntity report = logRepository.findById(reportId);
        if (report == null) {
            return "日志分析报告 #" + reportId + " 已删除";
        }
        if (!"completed".equals(report.getStatus())) {
            return null;
        }
        return "日志分析报告 #" + reportId + " 重新分析后已不再出现此问题";
    }

    private Long reportIdOf(WorkbenchItem item) {
        Map<String, Object> ref = parseJson(item.getSourceRefJson());
        Object raw = ref == null ? null : ref.get("reportId");
        if (raw == null) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException e) {
            return null;
        }
    }
    // ──────────────────────────── 日志报告 ────────────────────────────

    private List<WorkbenchItem> syncLogReports() {
        List<WorkbenchItem> items = new ArrayList<>();
        for (LogAnalysisReportEntity report : logRepository.findByStatus("completed")) {
            String project = projectOfReport(report);
            if (project == null) {
                log.debug("[WorkbenchSync] 报告 {} 没有项目路径，跳过", report.getReportId());
                continue;
            }
            items.add(toLogItem(report, project));
        }
        return items;
    }

    /** 报告归属的项目路径：query_params.projectPath 可能逗号分隔多路径；没有则经 app_id 查配置。 */
    String projectOfReport(LogAnalysisReportEntity report) {
        Map<String, Object> params = report.getQueryParams();
        if (params != null) {
            Object raw = params.get("projectPath");
            if (raw instanceof String s && !s.isBlank()) {
                for (String part : s.split(",")) {
                    String normalized = PathUtils.normalize(part.trim());
                    if (!normalized.isBlank()) {
                        return normalized;
                    }
                }
            }
        }
        String appId = report.getAppId();
        if (appId != null) {
            var config = appLogConfigRepository.findByAppId(appId);
            if (config != null && config.getProjectPath() != null && !config.getProjectPath().isBlank()) {
                return PathUtils.normalize(config.getProjectPath());
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private WorkbenchItem toLogItem(LogAnalysisReportEntity report, String project) {
        Map<String, Object> errorSummary = report.getErrorSummary();
        Map<String, Object> rootCause = report.getRootCause();
        List<Map<String, Object>> fixes = report.getFixSuggestions();

        String errorType = report.getErrorType();
        if (errorType == null && errorSummary != null) {
            errorType = asString(errorSummary.get("rootCauseException"));
            if (errorType == null) {
                errorType = asString(errorSummary.get("errorType"));
            }
        }
        if (errorType == null || errorType.isBlank()) {
            errorType = "异常";
        }

        String message = errorSummary == null ? null : asString(errorSummary.get("message"));
        String title = errorType + (message == null || message.isBlank() ? "" : "：" + truncate(message, 80));

        Map<String, Object> topFix = topPriorityFix(fixes);
        String severity = topFix == null ? "P2" : toSeverity(topFix.get("priority"));
        String suggestion = topFix == null ? null : asString(topFix.get("description"));

        String location = locationOf(report);
        String why = rootCause == null ? null : truncate(asString(rootCause.get("markdown")), 500);

        String confidence = null;
        String chainStatus = null;
        Map<String, Object> verification = asMap(rootCause == null ? null : rootCause.get("verification"));
        List<Map<String, Object>> hypotheses = asMapList(verification == null ? null : verification.get("hypotheses"));
        if (!hypotheses.isEmpty()) {
            Map<String, Object> first = hypotheses.get(0);
            confidence = asString(first.get("confidence"));
            chainStatus = asString(first.get("chainStatus"));
            if (why == null && first.get("title") != null) {
                why = asString(first.get("title"));
            }
        }
        if (confidence == null && rootCause != null) {
            confidence = asString(rootCause.get("confidence"));
        }

        List<String> evidence = new ArrayList<>();
        if (rootCause != null && rootCause.get("evidenceAnchors") instanceof List<?> anchors) {
            for (Object anchor : anchors) {
                if (anchor instanceof Map<?, ?> a && a.get("summary") != null) {
                    evidence.add("[" + a.get("id") + "] " + a.get("summary"));
                }
            }
        }
        if (evidence.isEmpty() && location != null) {
            evidence.add("堆栈位置：" + location);
        }

        long firstSeen = report.getCreatedAt() == null ? 0 : report.getCreatedAt().atZone(ZoneId.systemDefault()).toEpochSecond();
        long lastSeen = report.getUpdatedAt() == null ? firstSeen : report.getUpdatedAt().atZone(ZoneId.systemDefault()).toEpochSecond();
        int occurrences = report.getOccurrenceCount() == null ? 1 : Math.max(1, report.getOccurrenceCount());
        String fingerprint = report.getErrorFingerprint();
        String key = "log:" + project + ":" + (fingerprint == null || fingerprint.isBlank()
                ? String.valueOf(report.getReportId()) : fingerprint);

        return WorkbenchItem.builder()
                .itemKey(key)
                .source(WorkbenchItem.SOURCE_LOG)
                .projectPath(project)
                .title(title)
                .location(location)
                .severity(severity)
                .status(WorkbenchItem.STATUS_NEW)
                .confidence(confidence)
                .chainStatus(chainStatus)
                .why(why)
                .suggestion(suggestion)
                .evidenceJson(toJson(evidence))
                .sourceRefJson(toJson(Map.of("reportId", String.valueOf(report.getReportId()))))
                .occurrenceCount(occurrences)
                .firstSeenAt(firstSeen)
                .lastSeenAt(lastSeen)
                .build();
    }

    private String locationOf(LogAnalysisReportEntity report) {
        List<Map<String, Object>> snippets = report.getCodeSnippets();
        if (snippets != null) {
            for (Map<String, Object> frame : snippets) {
                String cls = asString(frame.get("className"));
                String method = asString(frame.get("methodName"));
                if (cls != null && method != null) {
                    Object line = frame.get("lineNumber");
                    return cls + "#" + method + (line == null ? "" : ":" + line);
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> topPriorityFix(List<Map<String, Object>> fixes) {
        if (fixes == null || fixes.isEmpty()) {
            return null;
        }
        Map<String, Object> best = null;
        int bestRank = Integer.MAX_VALUE;
        for (Map<String, Object> fix : fixes) {
            int rank = severityRank(fix.get("priority"));
            if (rank < bestRank) {
                bestRank = rank;
                best = fix;
            }
        }
        return best;
    }

    // ──────────────────────────── 架构产出 ────────────────────────────

    /** 架构来源本轮的候选，以及读过的范围：{@code aiProjects} 取到了新鲜深度分析的项目、{@code ruleProjects} 回退读了快照的项目。 */
    private record ArchSync(List<WorkbenchItem> items, Set<String> aiProjects, Set<String> ruleProjects) {}

    @SuppressWarnings("unchecked")
    private ArchSync syncArchitecture() {
        List<WorkbenchItem> items = new ArrayList<>();
        Set<String> aiProjects = new LinkedHashSet<>();
        Set<String> ruleProjects = new LinkedHashSet<>();
        long freshAfter = System.currentTimeMillis() / 1000L - ARCH_AI_FRESH_SECONDS;

        // 每个项目取 7 天内最新一次深度分析；项目名集合同时供规则快照回退（LinkedHashMap 保持入参项目顺序，供多仓归属兜底）
        Map<String, ArchAnalysis> aiIssuesByProject = new LinkedHashMap<>();
        for (AgentEvent event : agentEventRepository.findCheckpointsContaining(ARCH_REACT_NODE, freshAfter)) {
            Map<String, Object> payload = parseJson(event.getPayload());
            if (payload == null || !ARCH_REACT_NODE.equals(asString(payload.get("nodeName")))) {
                continue;
            }
            Map<String, Object> output = asMap(payload.get("output"));
            List<String> projects = projectPathsOf(output);
            if (projects.isEmpty()) {
                continue;
            }
            Map<String, Object> rootCauseResult = asMap(output == null ? null : output.get("rootCauseResult"));
            List<Map<String, Object>> issues = asMapList(rootCauseResult == null ? null : rootCauseResult.get("issues"));
            if (issues.isEmpty()) {
                continue;
            }
            // 每条待办记下来源会话：自动修复的实证阶段要回到这里取证据包
            ArchAnalysis analysis = new ArchAnalysis(event.getSessionId(), issues, rootCauseResult);
            for (String project : projects) {
                // 事件按时间倒序返回：每项目只留最新一次分析
                if (aiIssuesByProject.putIfAbsent(project, analysis) == null) {
                    aiProjects.add(project);
                }
            }
        }

        // 同一次多仓深度分析会出现在它覆盖的每个项目下：待办只落一份，按问题证据所属仓库归属，
        // 不能把同一批跨仓问题复制到每个仓库的待办表里（v8 多仓实测：4 仓分析会把每条问题复制 4 份）。
        Map<Long, ArchAnalysis> activeAnalysis = new LinkedHashMap<>();
        Map<Long, List<String>> projectsByAnalysis = new LinkedHashMap<>();
        for (Map.Entry<String, ArchAnalysis> entry : aiIssuesByProject.entrySet()) {
            ArchAnalysis analysis = entry.getValue();
            activeAnalysis.putIfAbsent(analysis.sessionId(), analysis);
            projectsByAnalysis.computeIfAbsent(analysis.sessionId(), k -> new ArrayList<>()).add(entry.getKey());
        }
        for (ArchAnalysis analysis : activeAnalysis.values()) {
            List<String> projects = projectsByAnalysis.getOrDefault(analysis.sessionId(), List.of());
            if (projects.isEmpty()) {
                continue;
            }
            for (Map<String, Object> issue : analysis.issues()) {
                String target = targetProjectOf(issue, projects);
                items.add(toArchAiItem(target, issue, analysis));
            }
        }

        // 没有新鲜深度分析的项目：退回最新规则快照（scope 即项目路径）
        for (String scope : snapshotRepository.listScopes()) {
            String project = PathUtils.normalize(scope);
            if (aiIssuesByProject.containsKey(project)) {
                continue;
            }
            ArchDiagnosisSnapshot snapshot = snapshotRepository.findLatestByScope(scope);
            if (snapshot == null || snapshot.getReportJson() == null) {
                continue;
            }
            Map<String, Object> report = parseJson(snapshot.getReportJson());
            List<Map<String, Object>> issues = asMapList(report == null ? null : report.get("issues"));
            for (Map<String, Object> issue : issues) {
                items.add(toArchRuleItem(project, snapshot, issue));
            }
            ruleProjects.add(project);
        }
        return new ArchSync(items, aiProjects, ruleProjects);
    }

    /** 一次架构深度分析的产出：会话 ID、问题列表和完整结果（含路线图）。 */
    record ArchAnalysis(long sessionId, List<Map<String, Object>> issues, Map<String, Object> result) {}

    private WorkbenchItem toArchAiItem(String project, Map<String, Object> issue, ArchAnalysis analysis) {
        String ref = asString(issue.get("ref"));
        String title = asString(issue.get("title"));
        String severity = toSeverity(issue.get("severity"));
        String verdict = asString(issue.get("verdict"));
        String rootCause = asString(issue.get("rootCause"));
        String suggestion = asString(issue.get("suggestion"));
        String reason = asString(issue.get("reason"));
        String location = asString(issue.get("location"));
        if (location == null) {
            location = asString(issue.get("className"));
        }
        List<String> evidence = new ArrayList<>();
        // 证据引用是回查证据包的钥匙，逐条原样保留
        for (String refLine : evidenceRefsOf(issue)) {
            evidence.add("架构证据：" + refLine);
        }
        if (reason != null && !reason.isBlank()) {
            evidence.add("判定依据：" + reason);
        }
        if (evidence.isEmpty()) {
            evidence.add("架构深度分析判定：" + verdict);
        }
        long now = System.currentTimeMillis() / 1000L;
        Map<String, Object> sourceRef = new java.util.LinkedHashMap<>();
        sourceRef.put("session", "arch-deep-analysis");
        sourceRef.put("sessionId", String.valueOf(analysis.sessionId()));
        sourceRef.put("ref", ref == null ? "" : ref);
        return WorkbenchItem.builder()
                .itemKey("arch:ai:" + project + ":" + (ref == null || ref.isBlank() ? sha16(title) : ref))
                .source(WorkbenchItem.SOURCE_ARCH_AI)
                .projectPath(project)
                .title(title == null ? "架构问题" : title)
                .location(location)
                .severity(severity)
                .status(WorkbenchItem.STATUS_NEW)
                .confidence("confirmed".equalsIgnoreCase(verdict) ? "high" : "medium")
                .chainStatus(verdict)
                .why(rootCause)
                .suggestion(suggestion)
                .evidenceJson(toJson(evidence))
                .sourceRefJson(toJson(sourceRef))
                .occurrenceCount(1)
                .firstSeenAt(now)
                .lastSeenAt(now)
                .build();
    }

    /** 问题的证据引用：正常是字符串列表；旧数据可能是形如 "['a', 'b']" 的字符串。 */
    static List<String> evidenceRefsOf(Map<String, Object> issue) {
        List<String> out = new ArrayList<>();
        Object refs = issue.get("evidenceRefs");
        if (refs instanceof List<?> list) {
            for (Object ref : list) {
                if (ref != null && !String.valueOf(ref).isBlank()) {
                    out.add(String.valueOf(ref).trim());
                }
            }
        } else if (refs instanceof String text && !text.isBlank()) {
            out.addAll(parseEvidenceRefs(text));
        }
        return out;
    }

    private WorkbenchItem toArchRuleItem(String project, ArchDiagnosisSnapshot snapshot, Map<String, Object> issue) {
        String message = asString(issue.get("message"));
        String severity = toSeverity(issue.get("severity"));
        String sourceLevel = asString(issue.get("sourceLevel"));
        String className = asString(issue.get("className"));
        String methodName = asString(issue.get("methodName"));
        String location = className == null ? sourceLevel
                : className + (methodName == null ? "" : "#" + methodName);
        List<String> evidence = new ArrayList<>();
        evidence.add("检测来源：" + (sourceLevel == null ? "规则" : sourceLevel));
        evidence.add("健康度快照：" + snapshot.getHealthScore() + " 分 / " + snapshot.getGrade() + " 级");
        long now = System.currentTimeMillis() / 1000L;
        return WorkbenchItem.builder()
                .itemKey("arch:rule:" + project + ":" + sha16(severity + "|" + sourceLevel + "|" + message))
                .source(WorkbenchItem.SOURCE_ARCH_RULE)
                .projectPath(project)
                .title(message == null ? "架构问题" : message)
                .location(location)
                .severity(severity)
                .status(WorkbenchItem.STATUS_NEW)
                .confidence(severity.equals("P0") ? "high" : "medium")
                .chainStatus("detected")
                .why(message)
                .suggestion(null)
                .evidenceJson(toJson(evidence))
                .sourceRefJson(toJson(Map.of("snapshotId", String.valueOf(snapshot.getId()))))
                .occurrenceCount(1)
                .firstSeenAt(now)
                .lastSeenAt(now)
                .build();
    }

    // ──────────────────────────── 工具方法 ────────────────────────────

    private static String today() {
        return LocalDate.now().toString();
    }

    private String toJson(Object value) {
        try {
            return value == null ? null : objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, Object> parseJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> casted = (Map<String, Object>) map;
            return casted;
        }
        return null;
    }

    private static List<Map<String, Object>> asMapList(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> map = asMap(item);
                if (map != null) {
                    out.add(map);
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<String> projectPathsOf(Map<String, Object> output) {
        List<String> out = new ArrayList<>();
        if (output == null) {
            return out;
        }
        Object paths = output.get("projectPaths");
        if (paths instanceof List<?> list) {
            for (Object path : list) {
                if (path instanceof String s && !s.isBlank()) {
                    out.add(PathUtils.normalize(s));
                }
            }
        }
        return out;
    }

    /** 多仓分析的问题归属：优先取问题证据里引用的仓库作用域；没有线索时退到第一个仓库。 */
    static String targetProjectOf(Map<String, Object> issue, List<String> projects) {
        if (projects == null || projects.isEmpty()) {
            return "";
        }
        if (projects.size() == 1) {
            return projects.get(0);
        }
        String text = String.valueOf(issue).toLowerCase(java.util.Locale.ROOT);
        for (String project : projects) {
            if (project != null && !project.isBlank()
                    && text.contains(project.toLowerCase(java.util.Locale.ROOT))) {
                return project;
            }
        }
        return projects.get(0);
    }

    /** 证据引用在报告里是形如 "['a', 'b']" 的字符串，拆回条目。 */
    static List<String> parseEvidenceRefs(String refs) {
        List<String> out = new ArrayList<>();
        String trimmed = refs.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        for (String part : trimmed.split(",")) {
            String clean = part.trim().replaceAll("^['\"]|['\"]$", "").trim();
            if (!clean.isBlank()) {
                out.add(clean);
            }
        }
        return out;
    }

    /** 兼容两套严重度写法：P0/P1/P2 与 High/Medium/Low（规则回退路径）。 */
    static String toSeverity(Object raw) {
        if (raw == null) {
            return "P2";
        }
        String value = String.valueOf(raw).trim();
        return switch (value.toUpperCase()) {
            case "P0", "HIGH" -> "P0";
            case "P1", "MEDIUM", "MIDDLE" -> "P1";
            case "P2", "LOW" -> "P2";
            default -> "P2";
        };
    }

    private static int severityRank(Object raw) {
        return switch (toSeverity(raw)) {
            case "P0" -> 0;
            case "P1" -> 1;
            default -> 2;
        };
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static String sha16(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((text == null ? "" : text).hashCode());
        }
    }
}
