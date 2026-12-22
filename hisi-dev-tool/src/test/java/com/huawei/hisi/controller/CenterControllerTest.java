package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.service.Phase2ProgressRegistry;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.ChainStateRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import com.huawei.hisi.piagent.PlanStore;
import com.huawei.hisi.piagent.ToolAuditService;
import com.huawei.hisi.workbench.repository.WorkbenchRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 待确认中心 / 运行托盘的聚合接口。 */
@DisplayName("聚合接口：/api/center")
class CenterControllerTest {

    private WorkbenchFixRunRepository runRepository;
    private WorkbenchRepository workbenchRepository;
    private AgentSessionRepository sessionRepository;
    private GenerationTaskRepository generationTaskRepository;
    private LogAnalysisRepository logAnalysisRepository;
    private Phase2ProgressRegistry phase2ProgressRegistry;
    private RuntimeRepository runtimeRepository;
    private AgentRepository agentRepository;
    private ChainStateRepository chainStateRepository;
    private IssueRepository issueRepository;
    private ProjectRepository projectRepository;
    private UserRepository userRepository;
    private ToolAuditService toolAuditService;
    private PlanStore planStore;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        runRepository = mock(WorkbenchFixRunRepository.class);
        workbenchRepository = mock(WorkbenchRepository.class);
        sessionRepository = mock(AgentSessionRepository.class);
        generationTaskRepository = mock(GenerationTaskRepository.class);
        logAnalysisRepository = mock(LogAnalysisRepository.class);
        phase2ProgressRegistry = new Phase2ProgressRegistry();
        runtimeRepository = mock(RuntimeRepository.class);
        agentRepository = mock(AgentRepository.class);
        chainStateRepository = mock(ChainStateRepository.class);
        issueRepository = mock(IssueRepository.class);
        projectRepository = mock(ProjectRepository.class);
        userRepository = mock(UserRepository.class);
        toolAuditService = mock(ToolAuditService.class);
        planStore = mock(PlanStore.class);
        when(runtimeRepository.listAllTasks()).thenReturn(List.of());
        when(chainStateRepository.listWaitingGate()).thenReturn(List.of());
        CenterController controller = new CenterController(runRepository, workbenchRepository,
                sessionRepository, generationTaskRepository, logAnalysisRepository, phase2ProgressRegistry,
                runtimeRepository, agentRepository, chainStateRepository, issueRepository,
                projectRepository, userRepository, toolAuditService, planStore);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private AgentSession session(long id, SessionStatus status, SessionType type, String uuid, String intent) {
        AgentSession s = AgentSession.builder().userId("u").status(status).sessionType(type).uuid(uuid).intent(intent).build();
        s.setId(id);
        return s;
    }

    @Test
    @DisplayName("待确认：修复方案确认 + 需求澄清/确认门 + 合入结论确认，分类正确")
    void pendingAggregatesAllSources() throws Exception {
        WorkbenchFixRun waiting = WorkbenchFixRun.builder().id(7L).itemKey("k1").status(WorkbenchFixRun.STATUS_WAITING_CONFIRM)
                .projectPath("/p").createdAt(100L).updatedAt(200L).build();
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_WAITING_CONFIRM)).thenReturn(List.of(waiting));
        when(workbenchRepository.findByKey("k1")).thenReturn(WorkbenchItem.builder().id(1L).itemKey("k1").title("t")
                .location("UserServiceImpl#createUser:26").projectPath("/p").build());
        when(sessionRepository.listByStatusesAndSessionType(
                List.of("WAITING_CLARIFY", "WAITING_HITL"), SessionType.DEMAND.name(), 50))
                .thenReturn(List.of(session(1L, SessionStatus.WAITING_CLARIFY, SessionType.DEMAND, "d-1", "需求澄清")));
        when(sessionRepository.listByStatusesAndSessionType(
                List.of("WAITING_CONFIRM"), SessionType.MERGE_ANALYSIS.name(), 50))
                .thenReturn(List.of(session(2L, SessionStatus.WAITING_CONFIRM, SessionType.MERGE_ANALYSIS, "m-1", "合入分析: a → b")));

        mockMvc.perform(get("/api/center/pending")
                        .requestAttr(SecurityContext.ATTR_NAME, new SecurityContext("admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[?(@.kind=='fix-run')]").exists())
                .andExpect(jsonPath("$.data[?(@.kind=='ram-demand-clarify')]").exists())
                .andExpect(jsonPath("$.data[?(@.kind=='merge')]").exists());
    }

    @Test
    @DisplayName("P8（2026-12-22）：门禁待批的工具调用与计划进待确认中心，只有管理员看得到")
    void pendingShowsApprovalKindsForAdminsOnly() throws Exception {
        when(toolAuditService.pendingApprovals(50)).thenReturn(List.of(
                Map.of("id", 1L, "tool", "bash", "created_at", 300L)));
        when(planStore.pending(50)).thenReturn(List.of(
                Map.of("id", 2L, "session_id", "wb-1", "created_at", 200L)));

        mockMvc.perform(get("/api/center/pending")
                        .requestAttr(SecurityContext.ATTR_NAME, new SecurityContext("admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.kind=='tool-approval')]").exists())
                .andExpect(jsonPath("$.data[?(@.kind=='plan')]").exists());

        when(userRepository.findByUsername("p3_dev")).thenReturn(java.util.Optional.of(
                new UserRepository.UserWithPassword(77L, "p3_dev", null, "MEMBER", "ACTIVE", 0L)));
        mockMvc.perform(get("/api/center/pending")
                        .requestAttr(SecurityContext.ATTR_NAME, new SecurityContext("p3_dev", "MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.kind=='tool-approval')]").doesNotExist())
                .andExpect(jsonPath("$.data[?(@.kind=='plan')]").doesNotExist());
    }

    @Test
    @DisplayName("P0-2 归属过滤：成员只看到自己发起的会话/修复和所在项目的门，看不到别人的与其它项目的")
    void pendingFiltersByOwnershipForMembers() throws Exception {
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_WAITING_CONFIRM)).thenReturn(List.of(
                WorkbenchFixRun.builder().id(1L).itemKey("k1").status(WorkbenchFixRun.STATUS_WAITING_CONFIRM)
                        .createdBy("p3_dev").projectPath("/p").updatedAt(300L).build(),
                WorkbenchFixRun.builder().id(2L).itemKey("k2").status(WorkbenchFixRun.STATUS_WAITING_CONFIRM)
                        .createdBy("someone-else").projectPath("/p").updatedAt(200L).build(),
                WorkbenchFixRun.builder().id(3L).itemKey("k3").status(WorkbenchFixRun.STATUS_WAITING_CONFIRM)
                        .createdBy(null).projectPath("/p").updatedAt(100L).build()));
        when(sessionRepository.listByStatusesAndSessionType(
                List.of("WAITING_CLARIFY", "WAITING_HITL"), SessionType.DEMAND.name(), 50))
                .thenReturn(List.of(session(1L, SessionStatus.WAITING_CLARIFY, SessionType.DEMAND, "d-1", "我的澄清")));
        when(sessionRepository.listByStatusesAndSessionType(
                List.of("WAITING_CONFIRM"), SessionType.MERGE_ANALYSIS.name(), 50)).thenReturn(List.of());
        TeamIssue mine = new TeamIssue(10L, 10, "proj-mine", null, "我的项目的门", null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        when(chainStateRepository.listWaitingGate()).thenReturn(List.of(
                new ChainStateRepository.ChainState(10L, 10L, 1L, "gate", null, 100L, null, 100L)));
        when(issueRepository.findById(10L)).thenReturn(java.util.Optional.of(mine));
        when(projectRepository.findMember("proj-mine", 77L)).thenReturn(java.util.Optional.of(
                new ProjectMember(1L, "proj-mine", 77L, "p3_dev", "MEMBER", "APPROVED", 0L)));
        when(userRepository.findByUsername("p3_dev")).thenReturn(java.util.Optional.of(
                new UserRepository.UserWithPassword(77L, "p3_dev", null, "MEMBER", "ACTIVE", 0L)));

        mockMvc.perform(get("/api/center/pending")
                        .requestAttr(SecurityContext.ATTR_NAME, new SecurityContext("p3_dev", "MEMBER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[?(@.kind=='fix-run')]", org.hamcrest.Matchers.hasSize(1)))
                .andExpect(jsonPath("$.data[?(@.kind=='gate')]").exists());
    }

    @Test
    @DisplayName("运行中：修复（含排队位次）+ 需求 + 精准定位（带进度）+ 图谱/向量 + 日志报告")
    void runningAggregatesAllSources() throws Exception {
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_RUNNING)).thenReturn(List.of(
                WorkbenchFixRun.builder().id(1L).itemKey("k1").status(WorkbenchFixRun.STATUS_RUNNING)
                        .currentStage("develop").projectPath("/p").updatedAt(300L).build()));
        when(runRepository.listByStatus(WorkbenchFixRun.STATUS_QUEUED)).thenReturn(List.of(
                WorkbenchFixRun.builder().id(2L).itemKey("k2").status(WorkbenchFixRun.STATUS_QUEUED)
                        .projectPath("/p").updatedAt(200L).build(),
                WorkbenchFixRun.builder().id(3L).itemKey("k3").status(WorkbenchFixRun.STATUS_QUEUED)
                        .projectPath("/p").updatedAt(100L).build()));
        when(workbenchRepository.findByKey(org.mockito.ArgumentMatchers.anyString())).thenReturn(
                WorkbenchItem.builder().id(1L).itemKey("k").title("t").location("L").projectPath("/p").build());
        when(sessionRepository.listByStatusesAndSessionType(List.of("RUNNING"), SessionType.DEMAND.name(), 50)).thenReturn(List.of());
        when(sessionRepository.listByStatusesAndSessionType(List.of("RUNNING"), SessionType.MERGE_ANALYSIS.name(), 50)).thenReturn(List.of());
        when(sessionRepository.listByStatusesAndSessionType(List.of("RUNNING"), SessionType.PHASE2.name(), 50)).thenReturn(List.of(
                session(9L, SessionStatus.RUNNING, SessionType.PHASE2, "p2-1", "精准定位")));
        phase2ProgressRegistry.put(9L, new Phase2ProgressRegistry.Progress(3, 1, "UserController#createUser"));
        when(generationTaskRepository.findRunningOrPending("KG")).thenReturn(List.of());
        when(generationTaskRepository.findRunningOrPending("VECTOR")).thenReturn(List.of());
        when(logAnalysisRepository.findByStatus("pending")).thenReturn(List.of());
        when(logAnalysisRepository.findByStatus("processing")).thenReturn(List.of());

        mockMvc.perform(get("/api/center/running")
                        .requestAttr(SecurityContext.ATTR_NAME, new SecurityContext("admin", "ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(4))
                .andExpect(jsonPath("$.data[?(@.kind=='fix-run' && @.status=='RUNNING')]").exists())
                .andExpect(jsonPath("$.data[?(@.status=='QUEUED')].progress.queuePosition").value(org.hamcrest.Matchers.hasItems(1, 2)))
                .andExpect(jsonPath("$.data[?(@.kind=='phase2')].progress.currentChain").exists());
    }
}
