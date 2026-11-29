package com.huawei.hisi.ram.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.config.RamSchemaInitializer;
import com.huawei.hisi.ram.contract.SchemaValidator;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.nodes.CheckpointReader;
import com.huawei.hisi.ram.nodes.VerifyInputAssembler;
import com.huawei.hisi.ram.nodes.VerifyNode;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.ram.repository.impl.JdbcAgentEventRepository;
import com.huawei.hisi.ram.repository.impl.JdbcAgentSessionRepository;
import com.huawei.hisi.workflow.CheckpointAwareNode;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 检查点感知装配（{@link CheckpointAwareNode}）的接线测试：verify 必须拿到
 * impact/implement/intent/acceptance_criteria 的真实并集，而不是管道语义下的
 * 空输入（历史缺陷：六项检查在空输入上恒真）。
 */
@DisplayName("DagExecutor checkpoint-aware input assembly")
class DagExecutorCheckpointAwareTest {

    private DagExecutor executor;
    private AgentSessionRepository sessionRepo;
    private AgentEventRepository eventRepo;

    @BeforeEach
    void setUp() throws Exception {
        Path dbFile = Files.createTempFile("ram-ca-test-", ".db");
        Files.deleteIfExists(dbFile);
        DataSource ds = new SingleConnectionDataSource("jdbc:sqlite:" + dbFile.toAbsolutePath(), true);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        new RamSchemaInitializer(jdbc).initialize();

        sessionRepo = new JdbcAgentSessionRepository(jdbc);
        eventRepo = new JdbcAgentEventRepository(jdbc);
        executor = new DagExecutor(eventRepo, sessionRepo, new ObjectMapper());
    }

    @Test
    @DisplayName("verify 用检查点装配真实输入：AC 未覆盖、入口未声明、状态变更缺失 → pass=false")
    void verifyNodeAssemblesRealInputAndFailsRealChecks() {
        AgentSession s = sessionRepo.save(AgentSession.newRunning("user-ca-1", SessionType.DEMAND));
        long sid = s.getId();

        DagNode clarify = node("clarify", input -> Map.of(
                "intent", "需要变更订单状态并新增状态枚举",
                "acceptance_criteria", List.of("所有状态变更都必须有数据迁移说明"),
                "project_paths", List.of("D:/p"), "projectHints", List.of("D:/p")));
        DagNode impact = node("impact", input -> Map.of(
                "methods_to_modify", List.of(Map.of("className", "com.demo.OrderService", "methodName", "syncStatus")),
                "affected_entries", Map.of(
                        "direct", List.of(Map.of("className", "com.demo.OrderController", "methodName", "updateOrder")),
                        "indirect", List.of()),
                "validation", Map.of("passed", true, "violations", List.of())));
        DagNode implement = node("implement", input -> Map.of(
                "biz_plan", Map.of("steps", List.of("修改状态流转"), "data_flow", "x"),
                "api_changes", List.of(),
                "state_machine_changes", List.of(),
                "data_model_changes", List.of(),
                "config_changes", List.of()));

        ObjectMapper mapper = new ObjectMapper();
        VerifyNode verify = new VerifyNode(new SchemaValidator(),
                new VerifyInputAssembler(new CheckpointReader(eventRepo, mapper), sessionRepo));

        ExecutionResult result = executor.run(List.of(clarify, impact, implement, verify), sid,
                Map.of("userRequirement", "订单状态改造"));

        assertThat(result.status()).isEqualTo(SessionStatus.DONE);

        // verify 的检查点输出：修复前恒 pass=true，现在应检出真实违规
        Map<String, Object> verifyOutput = latestOutput(sid, "verify", mapper);
        assertThat(verifyOutput.get("pass")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<String> blockers = (List<String>) verifyOutput.get("blockers");
        assertThat(blockers).isNotEmpty();
        assertThat(blockers).anyMatch(b -> b.contains("AC not addressed"));
        assertThat(blockers).anyMatch(b -> b.contains("state_machine_changes"));
    }

    @Test
    @DisplayName("reject 无反馈也必须重跑并注入固定提示（修复前等同 approve 被静默吞掉）")
    void rejectWithoutFeedbackForcesReexecution() {
        AgentSession s = sessionRepo.save(AgentSession.newRunning("user-ca-2", SessionType.DEMAND));
        long sid = s.getId();

        AtomicInteger execCount = new AtomicInteger();
        Map<String, Object> capturedFeedback = new LinkedHashMap<>();
        DagNode a = node("a", input -> {
            execCount.incrementAndGet();
            capturedFeedback.put("hitl_feedback", String.valueOf(input.get("hitl_feedback")));
            return Map.of("v", execCount.get());
        });
        DagNode b = node("b", input -> Map.of("done", true));

        Map<String, Object> initial = Map.of("q", "x");
        executor.run(List.of(a, b), sid, initial);
        assertThat(execCount.get()).isEqualTo(1);

        // 用户驳回 a，但没写反馈
        appendHitlRes(sid, "a", "reject", null);

        ExecutionResult second = executor.run(List.of(a, b), sid, initial);

        assertThat(execCount.get()).isEqualTo(2);
        assertThat(capturedFeedback.get("hitl_feedback")).isEqualTo("用户驳回了该输出但未说明原因");
        // a 重跑后停在 HITL 门（reject 不再被当作已确认）
        assertThat(second.status()).isEqualTo(SessionStatus.WAITING_HITL);
    }

    private Map<String, Object> latestOutput(long sid, String nodeName, ObjectMapper mapper) {
        for (int i = eventRepo.findBySessionId(sid).size() - 1; i >= 0; i--) {
            AgentEvent ev = eventRepo.findBySessionId(sid).get(i);
            if (ev.getType() != EventType.CHECKPOINT) continue;
            try {
                Map<?, ?> payload = mapper.readValue(ev.getPayload(), Map.class);
                if (nodeName.equals(payload.get("nodeName")) && payload.get("output") instanceof Map<?, ?> out) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    out.forEach((k, v) -> result.put(String.valueOf(k), v));
                    return result;
                }
            } catch (Exception ignored) {
                // skip malformed payload
            }
        }
        return Map.of();
    }

    private void appendHitlRes(long sid, String nodeName, String action, String feedback) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("action", action);
        if (feedback != null) payload.put("feedback", feedback);
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sid)
                .type(EventType.HITL_RES)
                .payload(new ObjectMapper().valueToTree(payload).toString())
                .idempotencyKey("hitl-res-" + sid + "-" + nodeName + "-" + System.nanoTime())
                .circuitState("OK").validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    private static DagNode node(String name, Function<Map<String, Object>, Map<String, Object>> fn) {
        return new DagNode() {
            @Override public String name() { return name; }
            @Override public String agentId() { return name + "-v1"; }
            @Override public Map<String, Object> execute(Map<String, Object> input) { return fn.apply(input); }
        };
    }
}
