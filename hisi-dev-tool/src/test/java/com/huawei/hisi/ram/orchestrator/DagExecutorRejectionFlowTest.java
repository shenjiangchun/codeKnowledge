package com.huawei.hisi.ram.orchestrator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.config.RamSchemaInitializer;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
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

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 人工门上的「驳回 → 重做 → 批准 / 编辑」（2026-12-15 修复）。
 *
 * <p>以前执行器拿输入哈希去匹配任意一份旧检查点：重做版的哈希是带着驳回意见算的，决策人批准之后输入里不再带意见，
 * 于是按原始输入的哈希捞回的是<b>被驳回的那一版</b>，重做版（和决策人在重做版上做的编辑）被悄悄丢掉。
 * 真实 SQLite。
 */
@DisplayName("DagExecutor：驳回 → 重做 → 批准")
class DagExecutorRejectionFlowTest {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** 首次运行只有需求；之后的运行带上了澄清回答，所以 clarify 会重做并停在它的人工门。 */
    private static final Map<String, Object> INITIAL = Map.of("q", "做 X");
    private static final Map<String, Object> WITH_ANSWERS = Map.of("q", "做 X", "answers", "范围包括导出");

    private DagExecutor executor;
    private AgentSessionRepository sessionRepo;
    private AgentEventRepository eventRepo;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = Files.createTempFile("ram-dag-reject-", ".db");
        Files.deleteIfExists(dbFile);
        DataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbFile.toAbsolutePath(), true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new RamSchemaInitializer(jdbc).initialize();
        sessionRepo = new JdbcAgentSessionRepository(jdbc);
        eventRepo = new JdbcAgentEventRepository(jdbc);
        executor = new DagExecutor(eventRepo, sessionRepo, mapper);
    }

    /** 上游节点：每执行一次给一个新版本号（v1、v2…），并记下每次拿到的输入。 */
    private record Upstream(String name, List<Map<String, Object>> inputsSeen) implements DagNode {
        @Override
        public String agentId() {
            return name + "-v1";
        }

        @Override
        public Map<String, Object> execute(Map<String, Object> input) {
            inputsSeen.add(new LinkedHashMap<>(input));
            return Map.of("intent", "v" + inputsSeen.size());
        }
    }

    /** 下游节点：原样带出上游给它的版本号。 */
    private record Downstream(String name, List<Map<String, Object>> inputsSeen) implements DagNode {
        @Override
        public String agentId() {
            return name + "-v1";
        }

        @Override
        public Map<String, Object> execute(Map<String, Object> input) {
            inputsSeen.add(new LinkedHashMap<>(input));
            return Map.of("involved", List.of(String.valueOf(input.get("intent"))));
        }
    }

    /** 一个两节点的流程（clarify → impact），记下两个节点每次拿到的输入。 */
    private final class Flow {
        final long sid = newSession();
        final List<Map<String, Object>> upstreamInputs = new ArrayList<>();
        final List<Map<String, Object>> downstreamInputs = new ArrayList<>();
        final List<DagNode> nodes =
                List.of(new Upstream("clarify", upstreamInputs), new Downstream("impact", downstreamInputs));

        ExecutionResult run(Map<String, Object> input) {
            return executor.run(nodes, sid, input);
        }

        /** 停在人工门之后的每一次续跑：输入和停门那次一样。 */
        ExecutionResult resume() {
            return run(WITH_ANSWERS);
        }
    }

    private long newSession() {
        return sessionRepo.save(AgentSession.newRunning("user-reject", SessionType.DEMAND)).getId();
    }

    /** 像编排层一样记一条人工门结论。 */
    private void hitl(long sid, String node, String action, String feedback) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", node);
        payload.put("action", action);
        if (feedback != null) {
            payload.put("feedback", feedback);
        }
        eventRepo.append(AgentEvent.builder().sessionId(sid).type(EventType.HITL_RES)
                .payload(mapper.writeValueAsString(payload))
                .idempotencyKey("res-" + System.nanoTime()).circuitState("OK").validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L).build());
    }

    /** 像编排层的 overwriteCheckpoint 一样：保留被替换那份检查点的 inputsHash，标 edited。 */
    private void editedCheckpoint(long sid, String node, Map<String, Object> output) throws Exception {
        String hash = null;
        for (AgentEvent ev : eventRepo.findBySessionId(sid)) {
            if (ev.getType() != EventType.CHECKPOINT) {
                continue;
            }
            Map<String, Object> payload = mapper.readValue(ev.getPayload(), MAP_TYPE);
            if (node.equals(payload.get("nodeName"))) {
                hash = String.valueOf(payload.get("inputsHash"));
            }
        }
        assertThat(hash).as("要编辑得先有一份检查点").isNotNull();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", node);
        payload.put("inputsHash", hash);
        payload.put("output", output);
        payload.put("edited", true);
        eventRepo.append(AgentEvent.builder().sessionId(sid).type(EventType.CHECKPOINT)
                .payload(mapper.writeValueAsString(payload))
                .idempotencyKey("ckpt-edit-" + System.nanoTime()).inputsHash(hash)
                .circuitState("OK").validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L).build());
    }

    /**
     * 走到「clarify 停在人工门」：第一次（只有需求）全部跑完；第二次带上澄清答案，clarify 的输入变了所以重做，
     * 做完停在它的人工门。此时 clarify 已经执行过两次，最新一版是 v2。
     */
    private Flow parkedAtGate() {
        Flow flow = new Flow();
        ExecutionResult first = flow.run(INITIAL);
        assertThat(first.status()).isEqualTo(SessionStatus.DONE);
        assertThat(first.lastNodeOutput()).containsEntry("involved", List.of("v1"));

        ExecutionResult parked = flow.resume();
        assertThat(parked.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(parked.executedNodes()).containsExactly("clarify");
        assertThat(flow.upstreamInputs).hasSize(2);
        return flow;
    }

    @Test
    @DisplayName("批准重做版之后：用重做版往下走，不重新生成，也不捞回被驳回的那一版")
    void approvingTheRedoneVersionKeepsIt() throws Exception {
        Flow flow = parkedAtGate();

        hitl(flow.sid, "clarify", "reject", "范围太窄");
        ExecutionResult redone = flow.resume();
        assertThat(redone.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(redone.executedNodes()).containsExactly("clarify");
        assertThat(flow.upstreamInputs.get(2)).containsEntry("hitl_feedback", "范围太窄");

        hitl(flow.sid, "clarify", "approve", null);
        ExecutionResult approved = flow.resume();

        assertThat(approved.status()).isEqualTo(SessionStatus.DONE);
        assertThat(approved.skippedNodes()).as("批准的是重做版，就不能再生成一版").containsExactly("clarify");
        assertThat(approved.executedNodes()).containsExactly("impact");
        assertThat(flow.upstreamInputs).as("clarify 一共执行了三次").hasSize(3);
        assertThat(approved.lastNodeOutput()).containsEntry("involved", List.of("v3"));
        assertThat(flow.downstreamInputs.get(1)).containsEntry("intent", "v3").doesNotContainKey("hitl_feedback");
    }

    @Test
    @DisplayName("重做版被决策人编辑过：之后用的是编辑后的那一版，下游照常往下走")
    void editedRedoneVersionIsKept() throws Exception {
        Flow flow = parkedAtGate();

        hitl(flow.sid, "clarify", "reject", "范围太窄");
        assertThat(flow.resume().status()).isEqualTo(SessionStatus.WAITING_HITL);

        hitl(flow.sid, "clarify", "edit", null);
        editedCheckpoint(flow.sid, "clarify", Map.of("intent", "决策人改过的"));
        ExecutionResult edited = flow.resume();

        assertThat(edited.status()).isEqualTo(SessionStatus.DONE);
        assertThat(edited.skippedNodes()).containsExactly("clarify");
        assertThat(edited.lastNodeOutput()).containsEntry("involved", List.of("决策人改过的"));
        assertThat(flow.upstreamInputs).hasSize(3);
    }

    @Test
    @DisplayName("重做版又被驳回：按新意见再重做一次；批准后用的是最新那一版")
    void rejectingTheRedoneVersionRedoesAgain() throws Exception {
        Flow flow = parkedAtGate();

        hitl(flow.sid, "clarify", "reject", "范围太窄");
        assertThat(flow.resume().status()).isEqualTo(SessionStatus.WAITING_HITL);
        hitl(flow.sid, "clarify", "reject", "还是太窄，把导出也算上");
        ExecutionResult again = flow.resume();

        assertThat(again.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(again.executedNodes()).containsExactly("clarify");
        assertThat(flow.upstreamInputs).hasSize(4);
        assertThat(flow.upstreamInputs.get(3)).containsEntry("hitl_feedback", "还是太窄，把导出也算上");

        hitl(flow.sid, "clarify", "approve", null);
        ExecutionResult approved = flow.resume();
        assertThat(approved.status()).isEqualTo(SessionStatus.DONE);
        assertThat(approved.skippedNodes()).containsExactly("clarify");
        assertThat(approved.lastNodeOutput()).containsEntry("involved", List.of("v4"));
    }

    @Test
    @DisplayName("没驳回过、只是编辑：编辑版生效，下游因为输入变了重跑（原有行为不变）")
    void editingWithoutRejectionStillCascades() throws Exception {
        Flow flow = parkedAtGate();

        hitl(flow.sid, "clarify", "edit", null);
        editedCheckpoint(flow.sid, "clarify", Map.of("intent", "手改的"));
        ExecutionResult edited = flow.resume();

        assertThat(edited.status()).isEqualTo(SessionStatus.DONE);
        assertThat(edited.skippedNodes()).containsExactly("clarify");
        assertThat(edited.executedNodes()).containsExactly("impact");
        assertThat(edited.lastNodeOutput()).containsEntry("involved", List.of("手改的"));
    }

    @Test
    @DisplayName("驳回时没写意见：照样重做；批准后同样保留重做版")
    void rejectionWithoutTextIsARedo() throws Exception {
        Flow flow = parkedAtGate();

        hitl(flow.sid, "clarify", "reject", null);
        ExecutionResult redone = flow.resume();
        assertThat(redone.executedNodes()).containsExactly("clarify");
        assertThat(redone.status()).isEqualTo(SessionStatus.WAITING_HITL);
        assertThat(flow.upstreamInputs.get(2).get("hitl_feedback")).isEqualTo("用户驳回了该输出但未说明原因");

        hitl(flow.sid, "clarify", "approve", null);
        ExecutionResult approved = flow.resume();
        assertThat(approved.status()).isEqualTo(SessionStatus.DONE);
        assertThat(approved.skippedNodes()).containsExactly("clarify");
        assertThat(approved.lastNodeOutput()).containsEntry("involved", List.of("v3"));
    }
}
