package com.huawei.hisi.workbench.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.model.ArchDiagnosisSnapshot;
import com.huawei.hisi.archdiagnosis.repository.ArchDiagnosisSnapshotRepository;
import com.huawei.hisi.model.AppLogConfig;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.repository.AppLogConfigRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.repository.LogAnalysisRepository.LogAnalysisReportEntity;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import com.huawei.hisi.workbench.event.WorkbenchItemsSyncedEvent;
import com.huawei.hisi.workbench.intranet.IntranetPlatformRegistry;
import com.huawei.hisi.workbench.intranet.IntranetSyncService;
import java.util.List;

class DebtItemSyncServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    /** 默认的发布器只记录：每个用例里 sync() 一共发出了哪些事件。 */
    private final List<Object> published = new ArrayList<>();

    private DebtItemSyncService service(LogAnalysisRepository logs, AppLogConfigRepository configs,
                                        ArchDiagnosisSnapshotRepository snapshots, AgentEventRepository events,
                                        WorkbenchRepository repo) {
        return service(logs, configs, snapshots, events, repo, mock(WorkbenchStatusMirror.class));
    }

    private DebtItemSyncService service(LogAnalysisRepository logs, AppLogConfigRepository configs,
                                        ArchDiagnosisSnapshotRepository snapshots, AgentEventRepository events,
                                        WorkbenchRepository repo, WorkbenchStatusMirror mirror) {
        // 内网源用零适配器的真实注册表：默认关闭,同步链路行为与之前完全一致
        IntranetSyncService intranet = new IntranetSyncService(new IntranetPlatformRegistry(List.of()));
        return new DebtItemSyncService(logs, configs, snapshots, events, repo, intranet, objectMapper,
                published::add, mirror, true);
    }

    // ──────────────────────────── 汇总后事件 ────────────────────────────

    @Test
    void syncPublishesOneEventCarryingTheNumberOfNewItems() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(9L);
        report.setErrorType("SQLException");
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        when(logs.findByStatus("completed")).thenReturn(List.of(report));
        service(logs, mock(AppLogConfigRepository.class), mock(ArchDiagnosisSnapshotRepository.class),
                mock(AgentEventRepository.class), mock(WorkbenchRepository.class)).sync();

        assertEquals(1, published.size());
        assertEquals(1, ((WorkbenchItemsSyncedEvent) published.get(0)).created());
    }

    @Test
    void syncStillPublishesWhenNothingIsNewSoUnmappedLeftoversGetRetried() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(9L);
        report.setErrorType("SQLException");
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        when(logs.findByStatus("completed")).thenReturn(List.of(report));
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        when(repo.listItems()).thenReturn(List.of(WorkbenchItem.builder().itemKey("log:D:/svc:9").build()));

        service(logs, mock(AppLogConfigRepository.class), mock(ArchDiagnosisSnapshotRepository.class),
                mock(AgentEventRepository.class), repo).sync();

        // 上一轮没映射成功的条目靠这一次补上，所以没有新增也要发
        assertEquals(1, published.size());
        assertEquals(0, ((WorkbenchItemsSyncedEvent) published.get(0)).created());
    }

    @Test
    void nothingToAggregatePublishesNothing() {
        service(mock(LogAnalysisRepository.class), mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class),
                mock(WorkbenchRepository.class)).sync();

        assertTrue(published.isEmpty());
    }

    @Test
    void aFailingListenerDoesNotTurnTheSyncIntoAFailure() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(9L);
        report.setErrorType("SQLException");
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        when(logs.findByStatus("completed")).thenReturn(List.of(report));
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        IntranetSyncService intranet = new IntranetSyncService(new IntranetPlatformRegistry(List.of()));
        DebtItemSyncService service = new DebtItemSyncService(logs, mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), repo, intranet,
                objectMapper, event -> { throw new IllegalStateException("映射失败"); }, mock(WorkbenchStatusMirror.class), true);

        // 待办已经落库：汇总必须照常返回统计，不能因为下游失败而抛出
        DebtItemSyncService.SyncStats stats = service.sync();

        assertEquals(1, stats.changed());
        verify(repo).upsertItem(any(WorkbenchItem.class));
    }

    // ──────────────────────────── 纯函数 ────────────────────────────

    @Test
    void severityMapsBothNotations() {
        assertEquals("P0", DebtItemSyncService.toSeverity("P0"));
        assertEquals("P0", DebtItemSyncService.toSeverity("HIGH"));
        assertEquals("P1", DebtItemSyncService.toSeverity("P1"));
        assertEquals("P1", DebtItemSyncService.toSeverity("Medium"));
        assertEquals("P2", DebtItemSyncService.toSeverity("LOW"));
        assertEquals("P2", DebtItemSyncService.toSeverity(null));
        assertEquals("P2", DebtItemSyncService.toSeverity("什么都不是"));
    }

    @Test
    void evidenceRefsAreSplitBackFromTheReportFormat() {
        assertEquals(List.of("a", "b c", "d"), DebtItemSyncService.parseEvidenceRefs("['a', 'b c', 'd']"));
        assertEquals(List.of("x"), DebtItemSyncService.parseEvidenceRefs("[x]"));
        assertTrue(DebtItemSyncService.parseEvidenceRefs("").isEmpty());
    }

    // ──────────────────────────── 项目归属 ────────────────────────────

    @Test
    void projectComesFromQueryParamsSplittingCommaSeparatedPaths() {
        DebtItemSyncService service = service(mock(LogAnalysisRepository.class), mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), mock(WorkbenchRepository.class));
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setQueryParams(Map.of("projectPath", "C:\\repos\\a, D:/repos/b/"));
        assertEquals("C:/repos/a", service.projectOfReport(report));
    }

    @Test
    void projectFallsBackToAppConfigWhenQueryParamsMissing() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        AppLogConfigRepository configs = mock(AppLogConfigRepository.class);
        AppLogConfig config = new AppLogConfig();
        config.setProjectPath("D:/svc");
        when(configs.findByAppId("app-1")).thenReturn(config);
        DebtItemSyncService service = service(logs, configs,
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), mock(WorkbenchRepository.class));
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setAppId("app-1");
        assertEquals("D:/svc", service.projectOfReport(report));
    }

    @Test
    void projectIsNullWithoutAnyLink() {
        DebtItemSyncService service = service(mock(LogAnalysisRepository.class), mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), mock(WorkbenchRepository.class));
        assertNull(service.projectOfReport(new LogAnalysisReportEntity()));
    }

    // ──────────────────────────── 日志映射 ────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void logReportBecomesItemWithHighestPriorityAndVerification() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(7L);
        report.setErrorType("NullPointerException");
        report.setErrorFingerprint("fp-1");
        report.setOccurrenceCount(3);
        report.setCreatedAt(LocalDateTime.of(2026, 11, 20, 10, 0));
        report.setUpdatedAt(LocalDateTime.of(2026, 11, 25, 9, 0));
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        report.setErrorSummary(Map.of("message", "Cannot invoke"));
        report.setRootCause(Map.of(
                "markdown", "## 根因结论\n\n内容",
                "confidence", "high",
                "verification", Map.of("hypotheses", List.of(Map.of(
                        "title", "依赖为空", "confidence", "medium", "chainStatus", "at_throw_site"))),
                "evidenceAnchors", List.of(Map.of("id", "E1", "summary", "堆栈帧"))));
        report.setFixSuggestions(List.of(
                Map.of("description", "低优先级", "priority", "P2"),
                Map.of("description", "先修这个", "priority", "P0")));
        report.setCodeSnippets(List.of(Map.of("className", "com.example.UserController", "methodName", "getUser", "lineNumber", 20)));
        when(logs.findByStatus("completed")).thenReturn(List.of(report));
        DebtItemSyncService service = service(logs, mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), repo);

        service.sync();

        ArgumentCaptor<WorkbenchItem> captor = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(captor.capture());
        WorkbenchItem item = captor.getValue();
        assertEquals("log:D:/svc:fp-1", item.getItemKey());
        assertEquals("NullPointerException：Cannot invoke", item.getTitle());
        assertEquals("P0", item.getSeverity());
        assertEquals("先修这个", item.getSuggestion());
        assertEquals("com.example.UserController#getUser:20", item.getLocation());
        assertEquals("medium", item.getConfidence());
        assertEquals("at_throw_site", item.getChainStatus());
        assertEquals(3, item.getOccurrenceCount());
        assertTrue(item.getEvidenceJson().contains("E1"));
        assertTrue(item.getWhy().startsWith("## 根因结论"));
    }

    @Test
    void userDecisionIsNotOverwrittenBySync() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(9L);
        report.setErrorType("SQLException");
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        when(logs.findByStatus("completed")).thenReturn(List.of(report));
        WorkbenchItem existing = WorkbenchItem.builder()
                .itemKey("log:D:/svc:9").status(WorkbenchItem.STATUS_IGNORED).build();
        when(repo.listItems()).thenReturn(List.of(existing));
        DebtItemSyncService service = service(logs, mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), repo);

        service.sync();

        ArgumentCaptor<WorkbenchItem> captor = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(captor.capture());
        // 同步提交的是 NEW（upsert 语句只更新内容列，不覆盖状态），落库由仓库的 SQL 保证
        assertEquals(WorkbenchItem.STATUS_NEW, captor.getValue().getStatus());
    }

    @Test
    void dayCountIsOnlyStampedOnFirstSeenOrOccurrenceGrowth() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        LogAnalysisReportEntity report = new LogAnalysisReportEntity();
        report.setReportId(9L);
        report.setErrorType("SQLException");
        report.setQueryParams(Map.of("projectPath", "D:/svc"));
        report.setOccurrenceCount(3);
        when(logs.findByStatus("completed")).thenReturn(List.of(report));

        // 1) 存量待办、出现次数不变：同步后不记账（修复前每轮都给今天盖章，导致所有曲线一模一样）
        WorkbenchItem existing = WorkbenchItem.builder()
                .itemKey("log:D:/svc:9").status(WorkbenchItem.STATUS_NEW).occurrenceCount(3).build();
        when(repo.listItems()).thenReturn(List.of(existing));
        service(logs, mock(AppLogConfigRepository.class), mock(ArchDiagnosisSnapshotRepository.class),
                mock(AgentEventRepository.class), repo).sync();
        verify(repo, never()).upsertDay(anyString(), anyString(), any(int.class));

        // 2) 首次出现的待办：按当天出现次数记账一次
        when(repo.listItems()).thenReturn(List.of());
        service(logs, mock(AppLogConfigRepository.class), mock(ArchDiagnosisSnapshotRepository.class),
                mock(AgentEventRepository.class), repo).sync();
        verify(repo).upsertDay(eq("log:D:/svc:9"), anyString(), eq(3));

        // 3) 出现次数较上次增长：按增量记账
        report.setOccurrenceCount(5);
        when(repo.listItems()).thenReturn(List.of(existing));
        service(logs, mock(AppLogConfigRepository.class), mock(ArchDiagnosisSnapshotRepository.class),
                mock(AgentEventRepository.class), repo).sync();
        verify(repo).upsertDay(eq("log:D:/svc:9"), anyString(), eq(2));
    }

    // ──────────────────────────── 架构聚合 ────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    void freshAiAnalysisWinsOverRuleSnapshot() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        when(logs.findByStatus("completed")).thenReturn(List.of());
        String checkpointPayload = """
                {"nodeName":"arch_react_agent","output":{
                  "projectPaths":["C:/proj/demo"],
                  "rootCauseResult":{"issues":[{
                    "ref":"I-01","title":"循环依赖","severity":"HIGH",
                    "rootCause":"两个域互相调用","evidenceRefs":"['risks[0] cyclic']",
                    "suggestion":"建立单向接口","verdict":"confirmed","reason":"证据充分"}]}}}
                """;
        AgentEvent event = AgentEvent.builder()
                .payload(checkpointPayload)
                .createdAt(System.currentTimeMillis() / 1000L - 3600)
                .build();
        when(events.findCheckpointsContaining(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of(event));
        DebtItemSyncService service = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo);

        service.sync();

        ArgumentCaptor<WorkbenchItem> captor = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(captor.capture());
        WorkbenchItem item = captor.getValue();
        assertEquals(WorkbenchItem.SOURCE_ARCH_AI, item.getSource());
        assertEquals("arch:ai:C:/proj/demo:I-01", item.getItemKey());
        assertEquals("P0", item.getSeverity());
        assertEquals("high", item.getConfidence());
        assertEquals("confirmed", item.getChainStatus());
        assertEquals("建立单向接口", item.getSuggestion());
        assertTrue(item.getEvidenceJson().contains("risks[0] cyclic"));
        // 该项目有新鲜 AI 结果，不读快照
        verify(snapshots, never()).findLatestByScope(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void multiRepoAiAnalysisCreatesOneItemPerIssueAndAttributesByEvidenceRepo() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        when(logs.findByStatus("completed")).thenReturn(List.of());
        String checkpointPayload = """
                {"nodeName":"arch_react_agent","output":{
                  "projectPaths":["C:/proj/a","C:/proj/b"],
                  "rootCauseResult":{"issues":[
                    {"ref":"I-01","title":"b 的循环依赖","severity":"HIGH","verdict":"confirmed",
                     "evidenceRefs":["C:/proj/b:domain:order","C:/proj/b:domain:pay"]},
                    {"ref":"I-02","title":"无仓库线索的全局问题","severity":"MEDIUM","verdict":"confirmed",
                     "evidenceRefs":"['risks[0] cyclic']"}]}}}
                """;
        AgentEvent event = AgentEvent.builder()
                .payload(checkpointPayload)
                .createdAt(System.currentTimeMillis() / 1000L - 3600)
                .build();
        when(events.findCheckpointsContaining(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of(event));
        DebtItemSyncService service = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo);

        service.sync();

        ArgumentCaptor<WorkbenchItem> captor = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo, org.mockito.Mockito.times(2)).upsertItem(captor.capture());
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (WorkbenchItem item : captor.getAllValues()) {
            keys.add(item.getItemKey());
        }
        assertEquals(java.util.Set.of("arch:ai:C:/proj/b:I-01", "arch:ai:C:/proj/a:I-02"), keys);
        verify(snapshots, never()).findLatestByScope(anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ruleSnapshotIsTheFallbackWithoutFreshAiAnalysis() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        when(logs.findByStatus("completed")).thenReturn(List.of());
        when(events.findCheckpointsContaining(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of());
        ArchDiagnosisSnapshot snapshot = ArchDiagnosisSnapshot.builder()
                .id(3L).scope("C:/proj/legacy").healthScore(62).grade("C")
                .reportJson("""
                        {"healthScore":62,"grade":"C","issues":[
                          {"source":"layer","sourceLevel":"package-cycle","severity":"MEDIUM",
                           "message":"service↔dao 循环","className":"com.legacy.Service"}]}
                        """)
                .build();
        when(snapshots.listScopes()).thenReturn(List.of("C:/proj/legacy"));
        when(snapshots.findLatestByScope("C:/proj/legacy")).thenReturn(snapshot);
        DebtItemSyncService service = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo);

        service.sync();

        ArgumentCaptor<WorkbenchItem> captor = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(captor.capture());
        WorkbenchItem item = captor.getValue();
        assertEquals(WorkbenchItem.SOURCE_ARCH_RULE, item.getSource());
        assertEquals("P1", item.getSeverity());
        assertEquals("com.legacy.Service", item.getLocation());
        assertTrue(item.getItemKey().startsWith("arch:rule:C:/proj/legacy:"));
    }

    // ──────────────────────────── 陈旧待办：已消失 / 恢复（2026-12-20 拍板） ────────────────────────────

    private static final String LEGACY = "C:/proj/legacy";
    private static final String DEMO = "C:/proj/demo";

    private static WorkbenchItem existing(long id, String key, String source, String project, String status) {
        return WorkbenchItem.builder().id(id).itemKey(key).source(source).projectPath(project)
                .title("存量待办").status(status).build();
    }

    /** 一个只剩规则快照的项目 {@value #LEGACY}：没有日志报告、没有新鲜深度分析，快照 issues 只有给定的几条。 */
    private static void stubSnapshotProject(LogAnalysisRepository logs, ArchDiagnosisSnapshotRepository snapshots,
                                            AgentEventRepository events, String... messages) {
        when(logs.findByStatus("completed")).thenReturn(List.of());
        when(events.findCheckpointsContaining(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of());
        when(snapshots.listScopes()).thenReturn(List.of(LEGACY));
        StringBuilder issues = new StringBuilder();
        for (String message : messages) {
            issues.append(issues.length() == 0 ? "" : ",")
                    .append("{\"source\":\"layer\",\"sourceLevel\":\"package-cycle\",\"severity\":\"MEDIUM\",\"message\":\"")
                    .append(message).append("\"}");
        }
        when(snapshots.findLatestByScope(LEGACY)).thenReturn(ArchDiagnosisSnapshot.builder()
                .id(3L).scope(LEGACY).healthScore(62).grade("C")
                .reportJson("{\"healthScore\":62,\"grade\":\"C\",\"issues\":[" + issues + "]}")
                .build());
    }

    /** {@value #DEMO} 有一轮新鲜深度分析，只判定出给定的几条问题。 */
    private static void stubAiProject(LogAnalysisRepository logs, ArchDiagnosisSnapshotRepository snapshots,
                                      AgentEventRepository events, String... refs) {
        when(logs.findByStatus("completed")).thenReturn(List.of());
        when(snapshots.listScopes()).thenReturn(List.of(DEMO));
        StringBuilder issues = new StringBuilder();
        for (String ref : refs) {
            issues.append(issues.length() == 0 ? "" : ",")
                    .append("{\"ref\":\"").append(ref).append("\",\"title\":\"循环依赖\",\"severity\":\"HIGH\",")
                    .append("\"verdict\":\"confirmed\"}");
        }
        AgentEvent event = AgentEvent.builder()
                .payload("{\"nodeName\":\"arch_react_agent\",\"output\":{\"projectPaths\":[\"" + DEMO + "\"],"
                        + "\"rootCauseResult\":{\"issues\":[" + issues + "]}}}")
                .createdAt(System.currentTimeMillis() / 1000L - 3600)
                .build();
        when(events.findCheckpointsContaining(anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(List.of(event));
    }

    @Test
    void ruleItemsMissingFromTheLatestSnapshotVanishWhileUserDecisionsAndInFlightItemsStay() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        WorkbenchStatusMirror mirror = mock(WorkbenchStatusMirror.class);
        stubSnapshotProject(logs, snapshots, events, "还在的问题");

        // 先空跑一轮，拿到快照里那条待办的键
        service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo).sync();
        ArgumentCaptor<WorkbenchItem> upserted = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(upserted.capture());
        String stillThereKey = upserted.getValue().getItemKey();

        WorkbenchItem stale = existing(101L, "arch:rule:" + LEGACY + ":stale", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_NEW);
        WorkbenchItem failed = existing(102L, "arch:rule:" + LEGACY + ":failed", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_FAILED);
        WorkbenchItem ignored = existing(103L, "arch:rule:" + LEGACY + ":ignored", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_IGNORED);
        WorkbenchItem running = existing(104L, "arch:rule:" + LEGACY + ":running", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_RUNNING);
        WorkbenchItem kept = existing(105L, "arch:rule:" + LEGACY + ":kept", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_NEW);
        kept.setManualKeep(true);
        WorkbenchItem stillThere = existing(106L, stillThereKey, WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_NEW);
        when(repo.listItems()).thenReturn(List.of(stale, failed, ignored, running, kept, stillThere));

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo, mirror).sync();

        // 未完成的（NEW / FAILED）转已消失；用户已决定的、修复中的、人工保留的、快照里还在的都不动
        assertEquals(2, stats.vanished());
        assertEquals(0, stats.reappeared());
        verify(repo).updateStatus(eq(101L), eq(WorkbenchItem.STATUS_VANISHED), any(), eq("最新健康度快照里已不存在此问题"));
        verify(repo).updateStatus(eq(102L), eq(WorkbenchItem.STATUS_VANISHED), any(), eq("最新健康度快照里已不存在此问题"));
        verify(repo, org.mockito.Mockito.times(2)).updateStatus(anyLong(), anyString(), any(), anyString());
        // 关单要说清为什么，并告诉用户可以恢复
        ArgumentCaptor<String> comments = ArgumentCaptor.forClass(String.class);
        verify(mirror, org.mockito.Mockito.times(2)).onItemStatusChanged(anyString(), eq(WorkbenchItem.STATUS_VANISHED), comments.capture());
        assertTrue(comments.getAllValues().stream().allMatch(c -> c.contains("最新健康度快照里已不存在此问题") && c.contains("恢复")),
                comments.getAllValues().toString());
        verify(mirror, never()).onItemStatusChanged(anyString(), eq(WorkbenchItem.STATUS_NEW), anyString());
    }

    @Test
    void aFreshAiAnalysisSupersedesOlderAiItemsAndTheRuleSnapshotOfThatProject() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        WorkbenchStatusMirror mirror = mock(WorkbenchStatusMirror.class);
        stubAiProject(logs, snapshots, events, "I-02");
        WorkbenchItem olderAi = existing(201L, "arch:ai:" + DEMO + ":I-01", WorkbenchItem.SOURCE_ARCH_AI, DEMO, WorkbenchItem.STATUS_NEW);
        WorkbenchItem ruleItem = existing(202L, "arch:rule:" + DEMO + ":old", WorkbenchItem.SOURCE_ARCH_RULE, DEMO, WorkbenchItem.STATUS_NEW);
        when(repo.listItems()).thenReturn(List.of(olderAi, ruleItem));

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo, mirror).sync();

        assertEquals(2, stats.vanished());
        verify(repo).updateStatus(eq(201L), eq(WorkbenchItem.STATUS_VANISHED), any(), eq("最新一轮架构深度分析已不再判定此问题"));
        verify(repo).updateStatus(eq(202L), eq(WorkbenchItem.STATUS_VANISHED), any(), eq("项目已有更新的架构深度分析，其中没有此问题"));
        // 该项目有新鲜 AI 结果：不读快照
        verify(snapshots, never()).findLatestByScope(anyString());
    }

    @Test
    void sourcesNotReadThisRoundAreNeverTreatedAsGone() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        WorkbenchStatusMirror mirror = mock(WorkbenchStatusMirror.class);
        stubSnapshotProject(logs, snapshots, events, "还在的问题");
        // 没有快照也没有深度分析的项目：本轮没读到它的来源
        WorkbenchItem unreadProject = existing(301L, "arch:rule:C:/proj/other:x", WorkbenchItem.SOURCE_ARCH_RULE, "C:/proj/other", WorkbenchItem.STATUS_NEW);
        // 超过 7 天的深度分析结果不是候选，但规则快照也没有资格否定它
        WorkbenchItem agedOutAi = existing(302L, "arch:ai:" + LEGACY + ":I-09", WorkbenchItem.SOURCE_ARCH_AI, LEGACY, WorkbenchItem.STATUS_NEW);
        // 内网平台：适配器失败时返回空列表，分不清「没有问题」和「没拉到」
        WorkbenchItem intranet = existing(303L, "intranet:plat:abc", WorkbenchItem.SOURCE_INTRANET, LEGACY, WorkbenchItem.STATUS_NEW);
        when(repo.listItems()).thenReturn(List.of(unreadProject, agedOutAi, intranet));

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo, mirror).sync();

        assertEquals(0, stats.vanished());
        verify(repo, never()).updateStatus(anyLong(), anyString(), any(), anyString());
        verifyNoInteractions(mirror);
    }

    @Test
    void logItemsVanishWhenTheirReportIsDeletedButNotWhileItIsBeingReanalysed() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        WorkbenchStatusMirror mirror = mock(WorkbenchStatusMirror.class);
        when(logs.findByStatus("completed")).thenReturn(List.of());
        WorkbenchItem deleted = existing(401L, "log:D:/svc:fp-old", WorkbenchItem.SOURCE_LOG, "D:/svc", WorkbenchItem.STATUS_NEW);
        deleted.setSourceRefJson("{\"reportId\":\"9\"}");
        WorkbenchItem inFlight = existing(402L, "log:D:/svc:fp-2", WorkbenchItem.SOURCE_LOG, "D:/svc", WorkbenchItem.STATUS_NEW);
        inFlight.setSourceRefJson("{\"reportId\":\"10\"}");
        when(repo.listItems()).thenReturn(List.of(deleted, inFlight));
        when(logs.findById(9L)).thenReturn(null);
        LogAnalysisReportEntity reanalysing = new LogAnalysisReportEntity();
        reanalysing.setReportId(10L);
        reanalysing.setStatus("processing");
        when(logs.findById(10L)).thenReturn(reanalysing);

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class),
                mock(ArchDiagnosisSnapshotRepository.class), mock(AgentEventRepository.class), repo, mirror).sync();

        // 报告已删除：消失；报告还在重新分析：等分析完的下一轮再判定
        assertEquals(1, stats.vanished());
        verify(repo).updateStatus(eq(401L), eq(WorkbenchItem.STATUS_VANISHED), any(), eq("日志分析报告 #9 已删除"));
        verify(repo, never()).updateStatus(eq(402L), anyString(), any(), anyString());
    }

    @Test
    void anItemThatReappearsInTheSourceIsRestoredToNewAndItsIssueReopened() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        WorkbenchStatusMirror mirror = mock(WorkbenchStatusMirror.class);
        stubSnapshotProject(logs, snapshots, events, "又出现的问题");
        service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo).sync();
        ArgumentCaptor<WorkbenchItem> upserted = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(upserted.capture());
        WorkbenchItem vanished = existing(501L, upserted.getValue().getItemKey(), WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_VANISHED);
        vanished.setCurrentRunId(77L);
        when(repo.listItems()).thenReturn(List.of(vanished));

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo, mirror).sync();

        assertEquals(0, stats.vanished());
        assertEquals(1, stats.reappeared());
        // 三参数的状态更新不带理由：恢复后的待办不再带着旧的消失理由
        verify(repo).updateStatus(501L, WorkbenchItem.STATUS_NEW, 77L);
        verify(repo, never()).updateStatus(anyLong(), anyString(), any(), anyString());
        verify(mirror).onItemStatusChanged(vanished.getItemKey(), WorkbenchItem.STATUS_NEW, DebtItemSyncService.REAPPEAR_COMMENT);
    }

    @Test
    void manualKeepIsClearedOnceTheSourceListsTheItemAgain() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        stubSnapshotProject(logs, snapshots, events, "又出现的问题");
        service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo).sync();
        ArgumentCaptor<WorkbenchItem> upserted = ArgumentCaptor.forClass(WorkbenchItem.class);
        verify(repo).upsertItem(upserted.capture());
        WorkbenchItem kept = existing(601L, upserted.getValue().getItemKey(), WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_NEW);
        kept.setManualKeep(true);
        when(repo.listItems()).thenReturn(List.of(kept));

        service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo).sync();

        verify(repo).clearManualKeep(601L);
    }

    @Test
    void anEmptySourceStillClosesTheStaleItemsInsteadOfReturningEarly() {
        LogAnalysisRepository logs = mock(LogAnalysisRepository.class);
        ArchDiagnosisSnapshotRepository snapshots = mock(ArchDiagnosisSnapshotRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        WorkbenchRepository repo = mock(WorkbenchRepository.class);
        // 快照还在，但一个问题都没有了
        stubSnapshotProject(logs, snapshots, events);
        WorkbenchItem stale = existing(701L, "arch:rule:" + LEGACY + ":stale", WorkbenchItem.SOURCE_ARCH_RULE, LEGACY, WorkbenchItem.STATUS_NEW);
        when(repo.listItems()).thenReturn(List.of(stale));

        DebtItemSyncService.SyncStats stats = service(logs, mock(AppLogConfigRepository.class), snapshots, events, repo).sync();

        assertEquals(0, stats.archItems());
        assertEquals(1, stats.vanished());
        verify(repo).updateStatus(eq(701L), eq(WorkbenchItem.STATUS_VANISHED), any(), anyString());
    }
}
