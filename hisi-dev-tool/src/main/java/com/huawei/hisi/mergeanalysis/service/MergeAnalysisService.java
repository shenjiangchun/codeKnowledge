package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.agentbase.AgentRegistry;
import com.huawei.hisi.workflow.ClarifyRequiredException;
import com.huawei.hisi.workflow.DagExecutor;
import com.huawei.hisi.workflow.DagNode;
import com.huawei.hisi.workflow.ExecutionPolicy;
import com.huawei.hisi.workflow.NodeEventSink;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jakarta.annotation.PreDestroy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
@Slf4j
public class MergeAnalysisService {

    private final AgentSessionRepository sessionRepository;
    private final AgentEventRepository eventRepository;
    private final DagExecutor dagExecutor;
    private final MergeAnalysisDagNodes dagNodes;
    private final ObjectMapper objectMapper;

    private final ExecutorService asyncExecutor = Executors.newFixedThreadPool(2);

    /**
     * 执行策略取自 {@code AgentRegistry} 里 {@code merge-analysis} 的声明（{@code skipHitl=true}）。
     * 合入分析是一次性分析流，页面上没有节点间确认入口：此前走 {@link DagExecutor#run(List, long, Map)}
     * 的无策略重载，拿到默认策略开了确认门，非首次运行时每个非末位节点后都会停在 WAITING_HITL，且无从确认。
     */
    private static final ExecutionPolicy EXECUTION_POLICY = ExecutionPolicy.fromMetadata(
            AgentRegistry.workflow("merge-analysis").map(w -> w.policy()).orElse(Map.of()));

    public MergeAnalysisService(AgentSessionRepository sessionRepository,
                                AgentEventRepository eventRepository,
                                DagExecutor dagExecutor,
                                MergeAnalysisDagNodes dagNodes,
                                ObjectMapper objectMapper) {
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.dagExecutor = dagExecutor;
        this.dagNodes = dagNodes;
        this.objectMapper = objectMapper;
    }

    public long createSession(String projectPath, String sourceBranch, String targetBranch) {
        long now = System.currentTimeMillis() / 1000L;
        AgentSession session = AgentSession.builder()
                .userId("merge-analysis")
                .planId(projectPath)
                .status(SessionStatus.RUNNING)
                .currentNode("diff_extract")
                .stepCount(0)
                .sessionType(SessionType.MERGE_ANALYSIS)
                .version(0)
                .projectPaths(projectPath)
                .sourceBranch(sourceBranch)
                .targetBranch(targetBranch)
                .createdAt(now)
                .updatedAt(now)
                .build();
        AgentSession saved = sessionRepository.save(session);
        log.info("[MergeAnalysis] Created session id={} for {}: {} -> {}", saved.getId(), projectPath, sourceBranch, targetBranch);
        return saved.getId();
    }

    /** 异步直接执行（保留给测试与内部单跑；平台触发一律走 {@link MergeAnalysisQueue} 单飞队列）。 */
    public void runAnalysis(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                            java.util.List<java.util.Map<String, Object>> images) {
        CompletableFuture.runAsync(
                () -> executeAnalysis(sessionId, projectPath, sourceBranch, targetBranch, images),
                asyncExecutor);
    }

    /** 同步执行一次合入分析（由单飞队列调用）。失败兜底标记 FAILED 后抛出。 */
    public void executeAnalysis(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                                java.util.List<java.util.Map<String, Object>> images) {
        try {
            // Store initial input as USER_MSG event (same pattern as RAM)
            storeInitialInput(sessionId, projectPath, sourceBranch, targetBranch, images);

            // Build input map for DagExecutor
            Map<String, Object> input = new LinkedHashMap<>();
            input.put("projectPath", projectPath);
            input.put("sourceBranch", sourceBranch);
            input.put("targetBranch", targetBranch);
            if (images != null && !images.isEmpty()) {
                input.put("images", images);
                log.info("[MergeAnalysis] Session {} — included {} images in input", sessionId, images.size());
            }

            log.info("[MergeAnalysis] Session {} — starting DAG execution", sessionId);
            com.huawei.hisi.workflow.ExecutionResult result =
                    dagExecutor.run(withCurrentNode(dagNodes.nodes(), sessionId, sessionRepository), sessionId, input,
                            EXECUTION_POLICY);
            log.info("[MergeAnalysis] Session {} — completed", sessionId);
            finishWithConfirmGate(sessionId, result);

        } catch (Exception e) {
            log.error("[MergeAnalysis] Session {} — failed: {}", sessionId, e.getMessage(), e);
            sessionRepository.updateStatus(sessionId, SessionStatus.FAILED);
            throw e;
        }
    }

    // ──────────────────────────── 当前节点随阶段更新（P34） ────────────────────────────

    /**
     * 会话的「当前节点」跟着阶段走（P34）。{@code DagExecutor} 执行到某个节点时不改会话行，
     * 以前建会话时写死的 {@code diff_extract} 一直不变，页面上一路显示第一步。
     * 这里把节点包一层：每个节点真正开始执行（缓存命中、被跳过的不算）时，把节点名写进会话行。
     * 写失败只记日志，不影响分析。
     */
    static List<DagNode> withCurrentNode(List<DagNode> nodes, long sessionId, AgentSessionRepository sessionRepository) {
        if (nodes == null || nodes.isEmpty()) {
            return nodes;
        }
        List<DagNode> wrapped = new ArrayList<>(nodes.size());
        for (DagNode node : nodes) {
            wrapped.add(new ProgressNode(node, sessionId, sessionRepository));
        }
        return wrapped;
    }

    /** 透明的节点包装：先登记「当前节点」，再原样交给真正的节点（含过程消息通道）。 */
    private record ProgressNode(DagNode delegate, long sessionId, AgentSessionRepository sessionRepository) implements DagNode {

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public String agentId() {
            return delegate.agentId();
        }

        @Override
        public Map<String, Object> execute(Map<String, Object> input) throws ClarifyRequiredException {
            return execute(input, null);
        }

        @Override
        public Map<String, Object> execute(Map<String, Object> input, NodeEventSink sink) throws ClarifyRequiredException {
            markCurrentNode(sessionId, delegate.name(), sessionRepository);
            return sink == null ? delegate.execute(input) : delegate.execute(input, sink);
        }
    }

    /** 把「当前节点」写进会话行；已经是这个节点、会话不在了或写失败时什么都不做。 */
    static void markCurrentNode(long sessionId, String nodeName, AgentSessionRepository sessionRepository) {
        try {
            sessionRepository.findById(sessionId).ifPresent(s -> {
                if (nodeName.equals(s.getCurrentNode())) {
                    return;
                }
                s.setCurrentNode(nodeName);
                sessionRepository.update(s);
            });
        } catch (RuntimeException e) {
            log.warn("[MergeAnalysis] Session {} — 更新当前节点为 {} 失败: {}", sessionId, nodeName, e.getMessage());
        }
    }

    /** 同步执行一次重跑（由单飞队列调用；rerun-from 端点与驳回重跑都经队列进来）。失败兜底标记 FAILED 后抛出。 */
    public void rerunFromNode(long sessionId, String nodeName) {
        try {
            // Recover context from AgentSession
            AgentSession session = sessionRepository.findById(sessionId).orElse(null);
            if (session == null) {
                log.error("[MergeAnalysis] rerunFromNode — session {} not found", sessionId);
                return;
            }

            String projectPath = session.getProjectPaths() != null ? session.getProjectPaths() : session.getPlanId();
            String sourceBranch = session.getSourceBranch();
            String targetBranch = session.getTargetBranch();

            Map<String, Object> input = new LinkedHashMap<>();
            input.put("projectPath", projectPath);
            input.put("sourceBranch", sourceBranch);
            input.put("targetBranch", targetBranch);

            // Inject clarify_history from prior events (same pattern as RAM resume)
            // Merge-analysis doesn't have clarify rounds, but we keep the pattern for consistency

            log.info("[MergeAnalysis] Session {} — rerunning from node {} with projectPath={}", sessionId, nodeName, projectPath);
            com.huawei.hisi.workflow.ExecutionResult result =
                    dagExecutor.run(withCurrentNode(dagNodes.nodes(), sessionId, sessionRepository), sessionId, input,
                            EXECUTION_POLICY);
            log.info("[MergeAnalysis] Session {} — rerun completed", sessionId);
            finishWithConfirmGate(sessionId, result);

        } catch (Exception e) {
            log.error("[MergeAnalysis] Session {} — rerun failed: {}", sessionId, e.getMessage(), e);
            sessionRepository.updateStatus(sessionId, SessionStatus.FAILED);
            throw e;
        }
    }

    // ──────────────────────────── 结论确认门 ────────────────────────────

    /** 终态门挂在影响面节点上：驳回反馈由 DagExecutor 注入该节点输入，强制重算影响面与测试范围。 */
    public static final String FINAL_GATE_NODE = "impact_analysis";

    /** 分析完整跑完后停在 WAITING_CONFIRM：结论等人确认/驳回，确认后才算 DONE。 */
    private void finishWithConfirmGate(long sessionId, com.huawei.hisi.workflow.ExecutionResult result) {
        if (result == null || result.status() != SessionStatus.DONE) {
            return;
        }
        appendHitlReq(sessionId, FINAL_GATE_NODE);
        sessionRepository.updateStatus(sessionId, SessionStatus.WAITING_CONFIRM);
        log.info("[MergeAnalysis] Session {} 结论已产出，等待确认", sessionId);
    }

    /** rerunFromNode 非空 = 本次操作登记了一次重跑，由调用方送进单飞队列（service 不持有队列，避免循环依赖）。 */
    public record ConfirmOutcome(boolean ok, String error, SessionStatus status, long nextSeq, String rerunFromNode) {
        public static ConfirmOutcome ok(SessionStatus status, long nextSeq) {
            return new ConfirmOutcome(true, null, status, nextSeq, null);
        }
        public static ConfirmOutcome queued(SessionStatus status, long nextSeq, String rerunFromNode) {
            return new ConfirmOutcome(true, null, status, nextSeq, rerunFromNode);
        }
        public static ConfirmOutcome error(String error) { return new ConfirmOutcome(false, error, null, 0, null); }
    }

    /**
     * 确认/驳回结论。确认 → DONE（分析已完整，确认只放行导出与关闭）；
     * 驳回 → 必填反馈，登记从影响面节点重跑（diff 不变），DagExecutor 把反馈注入重算。
     * 重跑本身不在本方法里发起：结论以 {@link ConfirmOutcome#rerunFromNode()} 交回调用方入队。
     */
    public ConfirmOutcome confirm(long sessionId, String action, String feedback) {
        AgentSession session = sessionRepository.findById(sessionId).orElse(null);
        if (session == null) {
            return ConfirmOutcome.error("会话不存在");
        }
        if (session.getStatus() != SessionStatus.WAITING_CONFIRM) {
            return ConfirmOutcome.error("会话不在待确认状态（当前：" + session.getStatus() + "）");
        }
        String act = "approve".equalsIgnoreCase(action) ? "approve"
                : "reject".equalsIgnoreCase(action) ? "reject" : null;
        if (act == null) {
            return ConfirmOutcome.error("action 只支持 approve / reject");
        }
        if ("reject".equals(act) && (feedback == null || feedback.isBlank())) {
            return ConfirmOutcome.error("驳回必须填写反馈");
        }

        appendHitlRes(sessionId, act, feedback == null ? "" : feedback);
        if ("approve".equals(act)) {
            sessionRepository.updateStatus(sessionId, SessionStatus.DONE);
            log.info("[MergeAnalysis] Session {} 结论已确认", sessionId);
        } else {
            session.setRerunFromNode(FINAL_GATE_NODE);
            session.setStatus(SessionStatus.RUNNING);
            sessionRepository.update(session);
            appendNodesCleared(sessionId, List.of("impact_analysis", "test_scope"));
            log.info("[MergeAnalysis] Session {} 结论被驳回，从 {} 重跑", sessionId, FINAL_GATE_NODE);
        }
        SessionStatus status = sessionRepository.findById(sessionId).map(AgentSession::getStatus).orElse(null);
        long nextSeq = eventRepository.findMaxSeq(sessionId);
        return "reject".equals(act)
                ? ConfirmOutcome.queued(status, nextSeq, FINAL_GATE_NODE)
                : ConfirmOutcome.ok(status, nextSeq);
    }

    private void appendHitlReq(long sessionId, String nodeName) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("stage", "final");
        appendEvent(sessionId, EventType.HITL_REQ, payload, "hitl-req-" + sessionId + "-" + System.nanoTime());
    }

    private void appendHitlRes(long sessionId, String action, String feedback) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", FINAL_GATE_NODE);
        payload.put("action", action);
        payload.put("feedback", feedback);
        appendEvent(sessionId, EventType.HITL_RES, payload, "hitl-res-" + sessionId + "-" + System.nanoTime());
    }

    private void appendNodesCleared(long sessionId, List<String> clearedNodes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clearedNodes", clearedNodes);
        appendEvent(sessionId, EventType.NODES_CLEARED, payload, "nodes-cleared-" + sessionId + "-" + System.nanoTime());
    }

    private void appendEvent(long sessionId, EventType type, Map<String, Object> payload, String idempotencyKey) {
        try {
            AgentEvent ev = AgentEvent.builder()
                    .sessionId(sessionId)
                    .type(type)
                    .payload(objectMapper.writeValueAsString(payload))
                    .idempotencyKey(idempotencyKey)
                    .circuitState("OK")
                    .validatorStatus("OK")
                    .createdAt(System.currentTimeMillis() / 1000L)
                    .build();
            eventRepository.append(ev);
        } catch (Exception e) {
            log.warn("[MergeAnalysis] Failed to append {} event: {}", type, e.getMessage());
        }
    }

    private void storeInitialInput(long sessionId, String projectPath, String sourceBranch, String targetBranch,
                                   java.util.List<java.util.Map<String, Object>> images) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            Map<String, Object> initialInput = new LinkedHashMap<>();
            initialInput.put("projectPath", projectPath);
            initialInput.put("sourceBranch", sourceBranch);
            initialInput.put("targetBranch", targetBranch);
            if (images != null && !images.isEmpty()) {
                initialInput.put("images", images);
            }
            payload.put("initialInput", initialInput);

            AgentEvent ev = AgentEvent.builder()
                    .sessionId(sessionId)
                    .type(EventType.USER_MSG)
                    .payload(objectMapper.writeValueAsString(payload))
                    .idempotencyKey("initial-input-" + sessionId)
                    .circuitState("OK")
                    .validatorStatus("OK")
                    .createdAt(System.currentTimeMillis() / 1000L)
                    .build();
            eventRepository.append(ev);
        } catch (Exception e) {
            log.error("[MergeAnalysis] Failed to store initial input for session {}: {}", sessionId, e.getMessage());
        }
    }

    @PreDestroy
    void shutdown() {
        // 这个池用的是默认线程工厂（非守护线程），跑过任务后不关会拖住 JVM 退出；显式关掉，不依赖"它恰好没人用"
        // （唯一使用方 runAnalysis 目前没有调用方）
        asyncExecutor.shutdownNow();
    }
}
