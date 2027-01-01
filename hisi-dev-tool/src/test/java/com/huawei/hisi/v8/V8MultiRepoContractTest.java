package com.huawei.hisi.v8;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.archdiagnosis.controller.ArchitectureDiagnosisController;
import com.huawei.hisi.archdiagnosis.repository.ArchDiagnosisSnapshotRepository;
import com.huawei.hisi.archdiagnosis.service.ArchDiagnosisReportService;
import com.huawei.hisi.archdiagnosis.service.ArchReportMarkdownExporter;
import com.huawei.hisi.archdiagnosis.domain.VerticalDomainNamer;
import com.huawei.hisi.controller.AppLogConfigController;
import com.huawei.hisi.controller.LogAnalysisController;
import com.huawei.hisi.glossary.controller.GlossaryController;
import com.huawei.hisi.glossary.model.GlossaryTerm;
import com.huawei.hisi.glossary.repository.GlossaryTermRepository;
import com.huawei.hisi.loganalysis.v2.LogAnalysisExecutorV2;
import com.huawei.hisi.loganalysis.v2.LogAnalysisV2Controller;
import com.huawei.hisi.mcp.McpToolSupport;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.AppLogConfig;
import com.huawei.hisi.model.LogAnalyzeRequest;
import com.huawei.hisi.neo4j.repository.Neo4jMethodNodeRepository;
import com.huawei.hisi.ram.chat.RamChatController;
import com.huawei.hisi.ram.chat.RamChatOrchestrator;
import com.huawei.hisi.ram.chat.RamChatWebSocketHandler;
import com.huawei.hisi.ram.chat.TurnRegistry;
import com.huawei.hisi.ram.chat.dto.CreateSessionRequest;
import com.huawei.hisi.ram.controller.RamController;
import com.huawei.hisi.ram.controller.RamStatusController;
import com.huawei.hisi.ram.mcp.McpResponse;
import com.huawei.hisi.ram.mcp.RamMcpServer;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.nodes.ProjectOverviewNode;
import com.huawei.hisi.ram.nodes.TechPlanNode;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.SessionMappingService;
import com.huawei.hisi.project.remote.service.RemoteProjectService;
import com.huawei.hisi.repository.AppLogConfigRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.service.LogAnalysisExecutor;
import com.huawei.hisi.service.LogCloudService;
import com.huawei.hisi.service.ReportExportService;
import com.huawei.hisi.utils.SnowflakeIdGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v8 多仓入参契约测试：所有「过去只支持单仓 / 本轮适配多仓」的接口，用多仓输入（repoId / projectId / 物理路径）
 * 验证参数解析、透传与输出是否正确（不触发真实模型/异步执行器）。
 */
@DisplayName("v8 多仓入参契约：所有适配多仓的接口")
class V8MultiRepoContractTest {

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        V8Identity.reset();
        ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE sys_project (id TEXT PRIMARY KEY, name TEXT, project_key TEXT, canonical_root TEXT)");
        jdbc.execute("""
                CREATE TABLE sys_project_repository (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, repo_id TEXT, repository_key TEXT,
                    repository_name TEXT, canonical_root TEXT, git_branch_default TEXT, is_primary INTEGER)
                """);
        jdbc.execute("CREATE TABLE v8_meta (k TEXT PRIMARY KEY, v TEXT)");
        jdbc.execute("CREATE TABLE path_id_mapping (old_path TEXT PRIMARY KEY, normalized_path TEXT, project_id TEXT, repo_id TEXT)");
        jdbc.update("INSERT INTO sys_project (id, name, project_key, canonical_root) VALUES ('p-multi', '多仓项目', 'multi', 'D:/proj/a')");
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p-multi', 'repo_a', 'rk-a', 'svc-a', 'D:/proj/a', 'master', 1)
                """);
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p-multi', 'repo_b', 'rk-b', 'svc-b', 'D:/proj/b', 'master', 0)
                """);
        jdbc.update("INSERT INTO v8_meta (k, v) VALUES ('identity_mode', 'id')");
        V8Identity.loadFrom(jdbc, "test");
    }

    @AfterEach
    void tearDown() {
        V8Identity.reset();
        if (ds != null) {
            ds.destroy();
        }
    }

    @Test
    void logAnalysisV1AndV2ResolveMultiProjectPathsIntoQueryParams() {
        LogCloudService cloud = mock(LogCloudService.class);
        LogAnalysisRepository repo = mock(LogAnalysisRepository.class);
        LogAnalysisExecutor exec = mock(LogAnalysisExecutor.class);
        ReportExportService export = mock(ReportExportService.class);
        LogAnalysisController v1 = new LogAnalysisController(cloud, new SnowflakeIdGenerator(1L, 1L), repo, exec, export);

        LogAnalyzeRequest req = new LogAnalyzeRequest();
        req.setMessage("boom");
        // 过去只有 projectPath：传多仓项目 ID 也能展开全部仓库，同时 projectPaths 列表合并解析
        req.setProjectPath("p-multi");
        req.setProjectPaths(List.of("D:/proj/a"));
        ApiResponse<?> r1 = v1.analyze(req);
        assertThat(r1.getCode()).isEqualTo(200);

        ArgumentCaptor<LogAnalysisRepository.LogAnalysisReportEntity> saved =
                ArgumentCaptor.forClass(LogAnalysisRepository.LogAnalysisReportEntity.class);
        verify(repo, timeout(1000).atLeastOnce()).save(saved.capture());
        LogAnalysisRepository.LogAnalysisReportEntity entity = saved.getValue();
        assertThat(String.valueOf(entity.getQueryParams().get("projectPath"))).isEqualTo("repo_a,repo_b");

        // v2 控制器同样把多仓列表解析成 repoId 并用逗号拼接
        LogAnalysisRepository repo2 = mock(LogAnalysisRepository.class);
        LogAnalysisExecutorV2 exec2 = mock(LogAnalysisExecutorV2.class);
        LogAnalysisController legacy = mock(LogAnalysisController.class);
        LogAnalysisV2Controller v2 = new LogAnalysisV2Controller(repo2, new SnowflakeIdGenerator(1L, 1L), exec2, legacy);
        LogAnalyzeRequest req2 = new LogAnalyzeRequest();
        req2.setMessage("boom2");
        req2.setProjectPaths(List.of("D:/proj/b", "p-multi"));
        assertThat(v2.analyze(req2).getCode()).isEqualTo(200);
        ArgumentCaptor<LogAnalysisRepository.LogAnalysisReportEntity> saved2 =
                ArgumentCaptor.forClass(LogAnalysisRepository.LogAnalysisReportEntity.class);
        verify(repo2, timeout(1000)).save(saved2.capture());
        assertThat(String.valueOf(saved2.getValue().getQueryParams().get("projectPath"))).isEqualTo("repo_b,repo_a");
    }

    @Test
    void ramStatusStartAcceptsMultiProjectInputsAndPassesBothPaths() throws Exception {
        SessionMappingService mapping = mock(SessionMappingService.class);
        AgentSessionRepository sessions = mock(AgentSessionRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        ProjectOverviewNode node = mock(ProjectOverviewNode.class);
        CountDownLatch latch = new CountDownLatch(1);
        final AgentSession[] savedHolder = new AgentSession[1];
        when(sessions.save(any(AgentSession.class))).thenAnswer(inv -> {
            AgentSession s = inv.getArgument(0);
            s.setId(99L);
            savedHolder[0] = s;
            return s;
        });
        when(sessions.update(any(AgentSession.class))).thenAnswer(inv -> Optional.of(inv.getArgument(0)));
        when(node.execute(anyMap())).thenAnswer(inv -> {
            latch.countDown();
            return Map.of("markdown_report", "ok");
        });
        RamStatusController ctrl = new RamStatusController(mapping, sessions, events, new ObjectMapper(), node);

        var resp = ctrl.startStatusAnalysis(new RamStatusController.StatusStartRequest(
                null, "quick", "q", null, "p-multi", null), null);
        assertThat(resp.getCode()).isEqualTo(200);
        assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> input = ArgumentCaptor.forClass(Map.class);
        verify(node).execute(input.capture());
        assertThat(input.getValue().get("projectPath")).isEqualTo("repo_a");
        assertThat(input.getValue().get("projectPaths")).isEqualTo(List.of("repo_a", "repo_b"));
        assertThat(savedHolder[0].getProjectPaths()).isEqualTo("[\"repo_a\",\"repo_b\"]");
    }

    @Test
    void ramSessionStartAcceptsMultiProjectInputs() throws Exception {
        RamMcpServer mcp = mock(RamMcpServer.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        AgentSessionRepository sessions = mock(AgentSessionRepository.class);
        TechPlanNode techPlan = mock(TechPlanNode.class);
        SessionMappingService mapping = mock(SessionMappingService.class);
        ReportExportService export = mock(ReportExportService.class);
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ExecutorService sameThread = mock(ExecutorService.class);
        doRunInline(sameThread);
        when(sessions.save(any(AgentSession.class))).thenAnswer(inv -> {
            AgentSession s = inv.getArgument(0);
            s.setId(42L);
            return s;
        });
        when(sessions.update(any(AgentSession.class))).thenAnswer(inv -> Optional.of(inv.getArgument(0)));
        when(mcp.invoke(eq("analyze_requirement"), anyMap()))
                .thenReturn(McpResponse.ok(Map.of("session_id", 42L, "status", "DONE")));
        RamController ctrl;
        try {
            java.lang.reflect.Constructor<RamController> ctor = RamController.class.getDeclaredConstructor(
                    RamMcpServer.class, AgentEventRepository.class, AgentSessionRepository.class, ObjectMapper.class,
                    TechPlanNode.class, SessionMappingService.class, ReportExportService.class,
                    java.util.concurrent.Executor.class, ScheduledExecutorService.class);
            ctor.setAccessible(true);
            ctrl = ctor.newInstance(mcp, events, sessions, new ObjectMapper(), techPlan, mapping, export,
                    (java.util.concurrent.Executor) sameThread, scheduler);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        var resp = ctrl.startSession(new RamController.StartSessionRequest(
                "需求", null, List.of("D:/proj/a", "D:/proj/b"), "alice", null, null, null), null);
        assertThat(resp.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> args = ArgumentCaptor.forClass(Map.class);
        verify(mcp, timeout(2000)).invoke(eq("analyze_requirement"), args.capture());
        assertThat(args.getValue().get("project_path")).isEqualTo("repo_a");
        assertThat(args.getValue().get("project_paths")).isEqualTo(List.of("repo_a", "repo_b"));
    }

    @Test
    void ramChatCreateSessionResolvesMultiProjectPaths() {
        AgentSessionRepository sessions = mock(AgentSessionRepository.class);
        AgentEventRepository events = mock(AgentEventRepository.class);
        RamChatOrchestrator orchestrator = mock(RamChatOrchestrator.class);
        TurnRegistry turns = mock(TurnRegistry.class);
        RamChatWebSocketHandler ws = mock(RamChatWebSocketHandler.class);
        final AgentSession[] saved = new AgentSession[1];
        when(sessions.save(any(AgentSession.class))).thenAnswer(inv -> {
            AgentSession s = inv.getArgument(0);
            s.setId(7L);
            saved[0] = s;
            return s;
        });
        RamChatController ctrl = new RamChatController(sessions, events, orchestrator, new ObjectMapper(), turns, ws);
        var resp = ctrl.createSession(new CreateSessionRequest(List.of("D:/proj/a", "p-multi"), "多仓项目", null));
        assertThat(resp.getCode()).isEqualTo(200);
        assertThat(saved[0].getProjectPaths()).isEqualTo("[\"repo_a\",\"repo_b\"]");
        verify(orchestrator, never()).startTurnAsync(anyLong(), anyString(), anyList());
    }

    @Test
    void glossaryListSupportsMultiProjectAndProjectId() {
        GlossaryTermRepository repo = mock(GlossaryTermRepository.class);
        GlossaryTermRepository real = repo;
        GlossaryTerm a = GlossaryTerm.builder().id(1L).projectPath("repo_a").term("A").synonym("a").build();
        GlossaryTerm b = GlossaryTerm.builder().id(2L).projectPath("repo_b").term("B").synonym("b").build();
        when(repo.findByProjectPath("repo_a")).thenReturn(List.of(a));
        when(repo.findByProjectPath("repo_b")).thenReturn(List.of(b));
        when(repo.insert(any(GlossaryTerm.class))).thenAnswer(inv -> inv.getArgument(0));
        GlossaryController ctrl = new GlossaryController(real);

        var multi = ctrl.list(null, List.of("D:/proj/a", "D:/proj/b"));
        assertThat(multi.getCode()).isEqualTo(200);
        assertThat(multi.getData()).extracting(GlossaryTerm::getTerm).containsExactlyInAnyOrder("A", "B");

        var byProject = ctrl.list("p-multi", null);
        assertThat(byProject.getCode()).isEqualTo(200);
        assertThat(byProject.getData()).hasSize(2);

        GlossaryTerm created = GlossaryTerm.builder().projectPath("D:/proj/a").term("C").synonym("c").build();
        var createdResp = ctrl.create(created);
        assertThat(createdResp.getCode()).isEqualTo(200);
        assertThat(created.getProjectPath()).isEqualTo("repo_a");
    }

    @Test
    void appLogConfigSaveResolvesCommaSeparatedMultiProjects() {
        AppLogConfigRepository repo = mock(AppLogConfigRepository.class);
        Neo4jMethodNodeRepository methodRepo = mock(Neo4jMethodNodeRepository.class);
        final AppLogConfig[] saved = new AppLogConfig[1];
        org.mockito.Mockito.doAnswer(inv -> {
            saved[0] = inv.getArgument(0);
            return null;
        }).when(repo).save(any(AppLogConfig.class));
        when(repo.findByAppId("app-multi")).thenAnswer(inv -> saved[0]);
        AppLogConfigController ctrl = new AppLogConfigController(repo, methodRepo);
        AppLogConfig cfg = AppLogConfig.builder().appId("app-multi").projectPath("D:/proj/a, D:/proj/b")
                .dslQuery("error").pullIntervalMinutes(5).enabled(true).build();
        var resp = ctrl.save(cfg);
        assertThat(resp.getCode()).isEqualTo(200);
        assertThat(saved[0].getProjectPath()).isEqualTo("repo_a,repo_b");
    }

    @Test
    void archDiagnosisReportMultiAndSnapshotsSingleRestriction() {
        ArchDiagnosisReportService reportService = mock(ArchDiagnosisReportService.class);
        ArchDiagnosisSnapshotRepository snapshotRepo = mock(ArchDiagnosisSnapshotRepository.class);
        ArchReportMarkdownExporter exporter = mock(ArchReportMarkdownExporter.class);
        VerticalDomainNamer namer = mock(VerticalDomainNamer.class);
        RemoteProjectService remote = mock(RemoteProjectService.class);
        when(remote.list()).thenReturn(List.of());
        when(reportService.generate(anyList(), any(), anyBoolean())).thenReturn(new LinkedHashMap<>());
        when(snapshotRepo.listTrendByScope(anyString(), eq(20))).thenReturn(List.of());
        ArchitectureDiagnosisController ctrl = new ArchitectureDiagnosisController(
                reportService, snapshotRepo, exporter, namer, new ObjectMapper(), remote);

        var report = ctrl.getReport(List.of("D:/proj/a", "D:/proj/b"), null, false);
        assertThat(report.getCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> paths = ArgumentCaptor.forClass(List.class);
        verify(reportService).generate(paths.capture(), any(), eq(false));
        assertThat(paths.getValue()).containsExactly("repo_a", "repo_b");

        // 快照历史确实应当单仓：多仓项目 ID 展开多个 → 400
        var multiSnapshot = ctrl.getSnapshots("p-multi", null, 20);
        assertThat(multiSnapshot.getCode()).isEqualTo(400);
        var singleSnapshot = ctrl.getSnapshots("D:/proj/a", null, 20);
        assertThat(singleSnapshot.getCode()).isEqualTo(200);
        verify(snapshotRepo).listTrendByScope("repo_a", 20);
    }

    @Test
    void mcpToolSupportResolvesMultiScopeAndProjectId() {
        McpToolSupport support = new McpToolSupport(new ObjectMapper());
        var scope = support.resolvePaths(null, List.of("D:/proj/b", "p-multi"), true);
        assertThat(scope.projectPaths()).containsExactly("repo_b", "repo_a");
        assertThat(support.resolvePath(null, "D:/proj/a", true)).isEqualTo("repo_a");
        var both = support.resolveBoth(null, List.of("D:/proj/a", "D:/proj/b"), null, true);
        assertThat(both.projectPaths()).containsExactly("repo_a", "repo_b");
    }

    private static void doRunInline(ExecutorService executor) {
        org.mockito.Mockito.doAnswer(inv -> {
            Runnable r = inv.getArgument(0);
            r.run();
            return null;
        }).when(executor).execute(any(Runnable.class));
    }
}
