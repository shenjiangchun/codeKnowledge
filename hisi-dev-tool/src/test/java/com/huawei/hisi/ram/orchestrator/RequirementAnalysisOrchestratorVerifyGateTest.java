package com.huawei.hisi.ram.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.config.RamSchemaInitializer;
import com.huawei.hisi.ram.contract.SchemaValidator;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.registry.AgentRegistry;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.repository.impl.JdbcAgentEventRepository;
import com.huawei.hisi.ram.repository.impl.JdbcAgentSessionRepository;
import com.huawei.hisi.workflow.DagExecutor;
import com.huawei.hisi.workflow.DagNode;
import com.huawei.hisi.workflow.ExecutionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 校验门：末尾的 verify 判没过时不再照样「完成」。第一次没过把阻塞项作为反馈自动把 implement 重做一次，
 * 仍没过就停在 verify 的人工门上。真实 SQLite + 真实 {@link DagExecutor}，只把两个节点换成假节点。
 */
@DisplayName("RequirementAnalysisOrchestrator 校验门")
class RequirementAnalysisOrchestratorVerifyGateTest {

    private static final String BLOCKER = "AC not addressed: 空列表时返回 []";

    private RequirementAnalysisOrchestrator orchestrator;
    private AgentSessionRepository sessionRepo;
    private AgentEventRepository eventRepo;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = Files.createTempFile("ram-orchestrator-verify-gate-", ".db");
        Files.deleteIfExists(dbFile);
        DataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbFile.toAbsolutePath(), true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new RamSchemaInitializer(jdbc).initialize();

        AgentSessionRepository sessions = new JdbcAgentSessionRepository(jdbc);
        AgentEventRepository events = new JdbcAgentEventRepository(jdbc);
        DagExecutor executor = new DagExecutor(events, sessions, new ObjectMapper());
        orchestrator = new RequirementAnalysisOrchestrator(
                executor, sessions, events, mock(AgentRegistry.class), mock(SchemaValidator.class),
                new ObjectMapper());
        sessionRepo = sessions;
        eventRepo = events;
        objectMapper = new ObjectMapper();
    }

    @Test
    @DisplayName("校验没过：阻塞项作为反馈自动把实现方案重做一次，重做后通过则照常完成")
    void failsOnceThenPassesAfterTheAutomaticRework() {
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(true));

        ExecutionResult first = orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        assertThat(first.status()).as("第一次运行停在实现方案的确认门上").isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(implementInputs).hasSize(1);

        // 决策人批准实现方案 → 校验没过 → 自动返工一次 → 再校验通过
        ExecutionResult result = orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);

        assertThat(result.status()).isEqualTo(SessionStatus.DONE);
        assertThat(implementInputs).hasSize(2);
        assertThat(implementInputs.get(0)).doesNotContainKey("hitl_feedback");
        assertThat(String.valueOf(implementInputs.get(1).get("hitl_feedback")))
                .as("重做时拿到的意见就是校验的阻塞项")
                .contains("自动校验").contains(BLOCKER);
        assertThat(sessionRepo.findById(sid).orElseThrow().getStatus()).isEqualTo(SessionStatus.DONE);
        assertThat(sessionRepo.findById(sid).orElseThrow().getRerunFromNode()).as("跑完后清掉强制重跑标记").isNull();
        assertThat(lastPayload(sid, EventType.HITL_REQ, "verify")).as("通过之后不该再弹人工门").isNull();
        assertThat(count(sid, EventType.CHECKPOINT, "verify")).isEqualTo(2);
        assertThat(payloads(sid, EventType.HITL_RES, "implement")).anySatisfy(p -> {
            assertThat(p.get("action")).isEqualTo("reject");
            assertThat(p.get("auto")).as("标明是校验门自动写的，不是决策人的意见").isEqualTo(true);
        });
    }

    @Test
    @DisplayName("重做一次仍没过：会话不算完成，停在 verify 的人工门上并带阻塞项；确认接受后照常完成")
    void stillFailingParksAtTheVerifyGateUntilAccepted() {
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(false));

        orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        ExecutionResult result = orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);

        assertThat(result.status()).as("返工之后仍没过，不能算完成").isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(result.lastNodeOutput()).containsEntry("pass", false);
        assertThat(implementInputs).as("只自动返工一次，不会循环重做").hasSize(2);

        Map<String, Object> gate = lastPayload(sid, EventType.HITL_REQ, "verify");
        assertThat(gate).isNotNull();
        assertThat(gate.get("kind")).isEqualTo("verify_rework");
        assertThat(gate.get("title")).isEqualTo("校验未通过，需要返工");
        assertThat(gate.get("blockers")).isEqualTo(List.of(BLOCKER));
        assertThat(gate.get("attempt")).isEqualTo(2);
        assertThat(gate.get("autoReworkDone")).isEqualTo(true);
        assertThat(((Map<?, ?>) gate.get("output")).get("pass")).isEqualTo(false);
        assertThat(sessionRepo.findById(sid).orElseThrow().getStatus()).isEqualTo(SessionStatus.WAITING_HITL);

        // 决策人在校验门上确认接受：阻塞项已知悉，会话照常完成，不再返工
        ExecutionResult accepted = orchestrator.confirmAndResume(sid, "verify", "approve", null, null, nodes);

        assertThat(accepted.status()).isEqualTo(SessionStatus.DONE);
        assertThat(implementInputs).hasSize(2);
        assertThat(sessionRepo.findById(sid).orElseThrow().getStatus()).isEqualTo(SessionStatus.DONE);
        // 留下来的是重做版（带着校验意见做出来的那一份），不是被返工的初版
        Map<String, Object> kept = lastPayload(sid, EventType.CHECKPOINT, "implement");
        assertThat(kept).isNotNull();
        assertThat(((Map<?, ?>) kept.get("output")).get("plan")).isEqualTo("改过的方案");
        assertThat(count(sid, EventType.CHECKPOINT, "implement")).isEqualTo(2);
    }

    @Test
    @DisplayName("在校验门上驳回：意见交给实现方案返工，仍没过再次停在人工门")
    void rejectingAtTheVerifyGateReworksThePlanWithTheFeedback() {
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(false));

        orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);
        assertThat(implementInputs).hasSize(2);

        ExecutionResult rejected = orchestrator.confirmAndResume(sid, "verify", "reject", "把空列表的场景补进方案", null, nodes);

        assertThat(rejected.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(implementInputs).hasSize(3);
        assertThat(implementInputs.get(2).get("hitl_feedback")).isEqualTo("把空列表的场景补进方案");
        assertThat(lastPayload(sid, EventType.HITL_REQ, "verify").get("attempt")).isEqualTo(3);
        assertThat(sessionRepo.findById(sid).orElseThrow().getStatus()).isEqualTo(SessionStatus.WAITING_HITL);
    }

    @Test
    @DisplayName("停在人工门后从 implement 重跑（走恢复接口）：每个新方案只自动返工一次，不会无限循环")
    void manualRerunFromImplementStaysBounded() {
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(false));

        orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);
        assertThat(implementInputs).hasSize(2);

        // 控制器的 rerun-from 接口做的事：记下从哪个节点强制重跑，然后调恢复接口
        AgentSession session = sessionRepo.findById(sid).orElseThrow();
        session.setRerunFromNode("implement");
        sessionRepo.update(session);
        ExecutionResult rerun = orchestrator.resume(sid, Map.of(), nodes);

        assertThat(rerun.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(implementInputs).as("人工重跑一次 + 自动返工一次").hasSize(4);
        assertThat(lastPayload(sid, EventType.HITL_REQ, "verify").get("attempt")).isEqualTo(4);
    }

    @Test
    @DisplayName("停在人工门后原样恢复：结果没变，回到同一个人工门，不返工")
    void resumingWithoutChangesReturnsToTheSameGate() {
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(false));

        orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);

        ExecutionResult resumed = orchestrator.resume(sid, Map.of(), nodes);

        assertThat(resumed.status()).as("没有新方案，也不会算完成").isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(implementInputs).hasSize(2);
        assertThat(lastPayload(sid, EventType.HITL_REQ, "verify").get("attempt")).isEqualTo(2);
    }

    @Test
    @DisplayName("配置成 off 时不拦：校验没过也照常完成、不返工（保持原有行为）")
    void gateSwitchedOffKeepsTheOldBehaviour() {
        ReflectionTestUtils.setField(orchestrator, "verifyGateMode", "off");
        long sid = sessionWithProject("/proj/a");
        List<Map<String, Object>> implementInputs = new ArrayList<>();
        List<DagNode> nodes = List.of(implement(implementInputs), verify(false));

        orchestrator.start(sid, Map.of("userRequirement", "给技能列表加 riskLevel 过滤"), nodes);
        ExecutionResult result = orchestrator.confirmAndResume(sid, "implement", "approve", null, null, nodes);

        assertThat(result.status()).isEqualTo(SessionStatus.DONE);
        assertThat(implementInputs).hasSize(1);
        assertThat(lastPayload(sid, EventType.HITL_REQ, "verify")).isNull();
    }

    @Test
    @DisplayName("阻塞项为空时用没通过的检查项顶上；返工意见逐条列出阻塞项并说明来自自动校验")
    void feedbackListsEveryBlocker() {
        assertThat(RequirementAnalysisOrchestrator.blockersOf(
                Map.of("blockers", List.of("b1", " "), "checks", List.of())))
                .containsExactly("b1");
        assertThat(RequirementAnalysisOrchestrator.blockersOf(Map.of("blockers", List.of(), "checks", List.of(
                Map.of("name", "api_changes_consistent", "passed", false, "detail", "Missing api_changes for: [A#b]"),
                Map.of("name", "impact_validation_passed", "passed", true, "detail", "x")))))
                .containsExactly("api_changes_consistent：Missing api_changes for: [A#b]");

        String feedback = RequirementAnalysisOrchestrator.reworkFeedback(List.of("b1", "b2"), 2);

        assertThat(feedback).startsWith("【自动校验】").contains("第 2 次").contains("1. b1").contains("2. b2");
    }

    /** 预建会话并记下项目路径——REST 入口就是这样建会话的。 */
    private long sessionWithProject(String path) {
        AgentSession session = sessionRepo.save(AgentSession.newRunning("user-verify-gate", SessionType.DEMAND));
        session.setProjectPaths("[\"" + path + "\"]");
        assertThat(sessionRepo.update(session)).as("预建会话应能记下项目路径").isPresent();
        return session.getId();
    }

    /** 实现方案节点：记下每次的输入（看返工时有没有拿到意见）；第一次给初版，之后给改过的版本。 */
    private static DagNode implement(List<Map<String, Object>> inputs) {
        return fake("implement", input -> {
            inputs.add(input);
            return Map.of("plan", inputs.size() == 1 ? "初版方案" : "改过的方案");
        });
    }

    /** 校验节点：方案改过之后，按参数决定这次校验过不过；没过时给出阻塞项。 */
    private static DagNode verify(boolean passAfterRework) {
        return fake("verify", input -> {
            boolean pass = "改过的方案".equals(input.get("plan")) && passAfterRework;
            Map<String, Object> check = new LinkedHashMap<>();
            check.put("name", "acceptance_criteria_addressed");
            check.put("passed", pass);
            check.put("detail", pass ? "All acceptance criteria mapped" : BLOCKER);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("checks", List.of(check));
            out.put("pass", pass);
            out.put("blockers", pass ? List.of() : List.of(BLOCKER));
            return out;
        });
    }

    private List<Map<String, Object>> payloads(long sid, EventType type, String nodeName) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentEvent ev : eventRepo.findBySessionId(sid)) {
            if (ev.getType() != type) {
                continue;
            }
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload != null && nodeName.equals(payload.get("nodeName"))) {
                out.add(payload);
            }
        }
        return out;
    }

    private Map<String, Object> lastPayload(long sid, EventType type, String nodeName) {
        List<Map<String, Object>> all = payloads(sid, type, nodeName);
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    private int count(long sid, EventType type, String nodeName) {
        return payloads(sid, type, nodeName).size();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    private record FakeNode(String name, Function<Map<String, Object>, Map<String, Object>> fn)
            implements DagNode {
        @Override public String agentId() { return name + "-v1"; }
        @Override public Map<String, Object> execute(Map<String, Object> input) { return fn.apply(input); }
    }

    private static DagNode fake(String name, Function<Map<String, Object>, Map<String, Object>> fn) {
        return new FakeNode(name, fn);
    }
}
