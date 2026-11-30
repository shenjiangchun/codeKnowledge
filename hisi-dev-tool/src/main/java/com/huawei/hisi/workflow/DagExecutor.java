package com.huawei.hisi.workflow;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.agentflow.AgentFlowCancelledException;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs an ordered list of {@link DagNode}s for a session with
 * checkpoint-aware "minimum recompute" semantics:
 *
 * <ul>
 *   <li>Each node's input is hashed via {@link InputsHasher}.</li>
 *   <li>If a prior {@code CHECKPOINT} event for the same {@code (sessionId, nodeName)}
 *       carries the same {@code inputsHash}, its cached output is reused and the
 *       node is reported as <em>skipped</em>.</li>
 *   <li>Otherwise the node is executed and a fresh {@code CHECKPOINT} event is
 *       appended.</li>
 *   <li>{@link ClarifyRequiredException} parks the session in
 *       {@code WAITING_CLARIFY}; any other exception fails the session.</li>
 * </ul>
 */
@Component
public class DagExecutor {

    private static final Logger log = LoggerFactory.getLogger(DagExecutor.class);

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AgentEventRepository eventRepo;
    private final AgentSessionRepository sessionRepo;
    private final ObjectMapper objectMapper;

    public DagExecutor(AgentEventRepository eventRepo,
                       AgentSessionRepository sessionRepo,
                       ObjectMapper objectMapper) {
        this.eventRepo = eventRepo;
        this.sessionRepo = sessionRepo;
        this.objectMapper = objectMapper;
    }

    public ExecutionResult run(List<DagNode> orderedNodes,
                               long sessionId,
                               Map<String, Object> initialInput) {
        return run(orderedNodes, sessionId, initialInput, ExecutionPolicy.DEFAULT);
    }

    /** 按工作流声明的执行策略执行（见 {@link ExecutionPolicy}）。 */
    public ExecutionResult run(List<DagNode> orderedNodes,
                               long sessionId,
                               Map<String, Object> initialInput,
                               ExecutionPolicy policy) {
        ExecutionPolicy effectivePolicy = policy == null ? ExecutionPolicy.DEFAULT : policy;
        List<String> executed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, Object> previousOutput = initialInput == null ? Map.of() : initialInput;

        // Load rerun-from-node flag: when set, activate force-rerun once we reach
        // that node (and stay active for downstream). Two independent bypass
        // conditions:
        //   1. isFirstRun — session has no prior CHECKPOINT events; bootstrap
        //      by executing all nodes (no cache to reuse, gate would otherwise
        //      fire before any user confirmation exists).
        //   2. forceRerun — re-run from a specific node requested; skip cache
        //      for the target and downstream, and skip the HITL gate (the user
        //      has already confirmed by asking for the re-run).
        String rerunFromNode = sessionRepo.findById(sessionId)
                .map(AgentSession::getRerunFromNode)
                .orElse(null);
        List<AgentEvent> sessionEvents = eventRepo.findBySessionId(sessionId);
        boolean isFirstRun = sessionEvents.isEmpty();
        boolean forceRerun = false;
        log.info("[DagExecutor] run start sid={} nodes={} initialInput.keys={} priorEvents={} rerunFrom={}",
                sessionId,
                orderedNodes.stream().map(DagNode::name).toList(),
                previousOutput.keySet(),
                sessionEvents.size(),
                rerunFromNode);

        for (int nodeIdx = 0; nodeIdx < orderedNodes.size(); nodeIdx++) {
            DagNode node = orderedNodes.get(nodeIdx);

            // Activate force-rerun once we reach the target node
            if (!forceRerun && node.name().equals(rerunFromNode)) {
                forceRerun = true;
                log.info("[DagExecutor] sid={} node={} — forceRerun activated",
                        sessionId, node.name());
            }

            Map<String, Object> input = previousOutput;

            // 需要跨节点取数的节点（verify 要 impact/implement/intent 并集、implement 要
            // clarify 的 acceptance_criteria）：按会话检查点重新装配真实输入，替代纯管道语义
            if (node instanceof CheckpointAwareNode aware) {
                input = aware.assembleInput(sessionId, input);
                log.info("[DagExecutor] sid={} node={} checkpoint-aware input assembled keys={}",
                        sessionId, node.name(), input.keySet());
            }

            // Inject rejection feedback into input if the user rejected this node's
            // prior output. This changes the inputsHash → forces cache miss → re-execute.
            String feedback = findRejectionFeedback(sessionEvents, node.name());
            if (feedback != null) {
                input = new LinkedHashMap<>(input);
                input.put("hitl_feedback", feedback);
                log.info("[DagExecutor] sid={} node={} injecting rejection feedback",
                        sessionId, node.name());
            }

            String inputsHash = InputsHasher.hash(input);

            // Skip cache lookup when bootstrap or force-rerun is active
            Map<String, Object> cached = (isFirstRun || forceRerun) ? null
                    : findCachedOutput(sessionEvents, node.name(), inputsHash);
            if (cached != null) {
                log.info("[DagExecutor] sid={} node={} CACHE HIT inputsHash={} cachedOutput.keys={}",
                        sessionId, node.name(), inputsHash, cached.keySet());
                skipped.add(node.name());
                previousOutput = cached;
                continue;
            }

            log.info("[DagExecutor] sid={} node={} EXECUTE inputsHash={} input.keys={} forceRerun={}",
                    sessionId, node.name(), inputsHash, input.keySet(), forceRerun);
            if (effectivePolicy.emitNodeEvents()) {
                appendNodeStart(sessionId, node.name());
            }
            NodeEventSink sink = effectivePolicy.emitNodeEvents()
                    ? msg -> appendNodeDelta(sessionId, node.name(), msg)
                    : msg -> {};
            Map<String, Object> output;
            try {
                output = node.execute(input, sink);
            } catch (ClarifyRequiredException ce) {
                log.info("[DagExecutor] sid={} node={} CLARIFY_REQ questions={}",
                        sessionId, node.name(), ce.getClarifyQuestions());
                appendClarifyReq(sessionId, node.name(), ce.getClarifyQuestions(), input, ce.getPartialOutput());
                sessionRepo.updateStatus(sessionId, SessionStatus.WAITING_CLARIFY);
                return new ExecutionResult(
                        sessionId, SessionStatus.WAITING_CLARIFY, executed, skipped, previousOutput);
            } catch (AgentFlowCancelledException cancelled) {
                // 用户主动中止：按失败收尾（会话状态由发起方还原为 ABORTED），但不当作错误打日志
                log.info("[DagExecutor] sid={} node={} CANCELLED by user", sessionId, node.name());
                appendError(sessionId, node.name(), cancelled);
                sessionRepo.updateStatus(sessionId, SessionStatus.FAILED);
                return new ExecutionResult(
                        sessionId, SessionStatus.FAILED, executed, skipped, previousOutput);
            } catch (RuntimeException ex) {
                log.error("[DagExecutor] sid={} node={} FAILED message={} type={}",
                        sessionId, node.name(), ex.getMessage(), ex.getClass().getName(), ex);
                appendError(sessionId, node.name(), ex);
                sessionRepo.updateStatus(sessionId, SessionStatus.FAILED);
                return new ExecutionResult(
                        sessionId, SessionStatus.FAILED, executed, skipped, previousOutput);
            }

            Map<String, Object> safeOutput = output == null ? Map.of() : output;
            log.info("[DagExecutor] sid={} node={} OK output.keys={}",
                    sessionId, node.name(), safeOutput.keySet());
            appendCheckpoint(sessionId, node.name(), inputsHash, safeOutput);
            if (effectivePolicy.emitNodeEvents()) {
                appendNodeComplete(sessionId, node.name());
            }
            executed.add(node.name());
            previousOutput = safeOutput;

            // Inter-node confirmation gate: pause after each node (except the last)
            // to let the user review the output before proceeding. Skipped on
            // first-run (bootstrap) and on force-rerun (user already asked
            // for re-execution); workflows may also disable the gate via
            // ExecutionPolicy (e.g. batch-style one-shot analyses).
            boolean isLastNode = (nodeIdx == orderedNodes.size() - 1);
            boolean skipGate = isFirstRun || forceRerun || !effectivePolicy.interNodeHitlEnabled();
            if (!isLastNode && !skipGate && !isNodeConfirmed(sessionEvents, node.name())) {
                log.info("[DagExecutor] sid={} node={} HITL_REQ — awaiting confirmation",
                        sessionId, node.name());
                appendHitlReq(sessionId, node.name(), safeOutput);
                sessionRepo.updateStatus(sessionId, SessionStatus.WAITING_HITL);
                return new ExecutionResult(
                        sessionId, SessionStatus.WAITING_HITL, executed, skipped, previousOutput);
            }
        }

        log.info("[DagExecutor] sid={} DONE executed={} skipped={}",
                sessionId, executed, skipped);
        sessionRepo.updateStatus(sessionId, SessionStatus.DONE);
        if (rerunFromNode != null) {
            sessionRepo.clearRerunFromNode(sessionId);
        }
        return new ExecutionResult(sessionId, SessionStatus.DONE, executed, skipped, previousOutput);
    }

    private Map<String, Object> findCachedOutput(List<AgentEvent> events,
                                                 String nodeName,
                                                 String inputsHash) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CHECKPOINT) {
                continue;
            }
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null) continue;
            if (!nodeName.equals(payload.get("nodeName"))) continue;
            if (!inputsHash.equals(payload.get("inputsHash"))) continue;
            Object out = payload.get("output");
            if (out instanceof Map<?, ?> m) {
                Map<String, Object> result = new LinkedHashMap<>();
                m.forEach((k, v) -> result.put(String.valueOf(k), v));
                return result;
            }
            return Map.of();
        }
        return null;
    }

    private Map<String, Object> parsePayload(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    private void appendCheckpoint(long sessionId, String nodeName,
                                  String inputsHash, Map<String, Object> output) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("inputsHash", inputsHash);
        payload.put("output", output);
        String key = "ckpt-" + sessionId + "-" + nodeName + "-" + inputsHash;
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.CHECKPOINT)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .inputsHash(inputsHash)
                .circuitState("OK")
                // 确定性门禁（observe 形态）：verify/impact 的确定性校验不过，如实写 FAIL
                .validatorStatus(validatorStatusOf(nodeName, output))
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    /** 确定性校验的客观结论：verify.pass=false 或 impact.validation.passed=false → FAIL。 */
    private static String validatorStatusOf(String nodeName, Map<String, Object> output) {
        if ("verify".equals(nodeName) && Boolean.FALSE.equals(output.get("pass"))) {
            return "FAIL";
        }
        if ("impact".equals(nodeName) && output.get("validation") instanceof Map<?, ?> v
                && Boolean.FALSE.equals(v.get("passed"))) {
            return "FAIL";
        }
        return "OK";
    }

    private void appendNodeStart(long sessionId, String nodeName) {
        appendNodeLifecycle(sessionId, nodeName, EventType.NODE_START);
    }

    private void appendNodeComplete(long sessionId, String nodeName) {
        appendNodeLifecycle(sessionId, nodeName, EventType.NODE_COMPLETE);
    }

    /** Appends a {@code NODE_START}/{@code NODE_COMPLETE} lifecycle event carrying the executed node name. */
    private void appendNodeLifecycle(long sessionId, String nodeName, EventType type) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        String key = "node-event-" + sessionId + "-" + nodeName + "-" + type.name() + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(type)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    /** Appends a {@code NODE_DELTA} progress event carrying the node name + a user-facing message. */
    private void appendNodeDelta(long sessionId, String nodeName, String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("message", message);
        String key = "node-delta-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.NODE_DELTA)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    private void appendClarifyReq(long sessionId, String nodeName, List<String> questions,
                                   Map<String, Object> originalInput,
                                   Map<String, Object> partialOutput) {
        int roundNo = (int) eventRepo.countBySessionIdAndType(sessionId, EventType.CLARIFY_REQ) + 1;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("questions", questions);
        payload.put("originalInput", originalInput);
        if (partialOutput != null && !partialOutput.isEmpty()) {
            payload.put("partialOutput", partialOutput);
        }
        String key = "clarify-req-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.CLARIFY_REQ)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .clarifyRoundNo(roundNo)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    private void appendError(long sessionId, String nodeName, Throwable t) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("error", String.valueOf(t.getMessage()));
        payload.put("type", t.getClass().getName());
        String key = "error-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.ERROR)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("FAIL")
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    private void appendHitlReq(long sessionId, String nodeName, Map<String, Object> output) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("output", output);
        String key = "hitl-req-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.HITL_REQ)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(nowEpoch())
                .build();
        eventRepo.append(ev);
    }

    /**
     * Checks whether a node has been confirmed via a {@code HITL_RES} event
     * after its most recent {@code CHECKPOINT}. Scans backwards so the most
     * recent cycle is evaluated first.
     */
    private boolean isNodeConfirmed(List<AgentEvent> events, String nodeName) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null) continue;
            if (!nodeName.equals(payload.get("nodeName"))) continue;

            if (ev.getType() == EventType.HITL_RES) {
                // reject 不等于确认：即使没写反馈也要让节点重跑（findRejectionFeedback 注入固定提示）
                return !"reject".equals(payload.get("action"));
            }
            if (ev.getType() == EventType.CHECKPOINT) {
                // 用户编辑后提交的那份输出本身就是一次确认，不必再让人确认一遍自己改过的内容
                return Boolean.TRUE.equals(payload.get("edited"));
            }
        }
        return false;
    }

    /**
     * If the user rejected a node's output, find the feedback string so it can
     * be injected into the node's next execution input, changing the inputsHash
     * and forcing a cache miss.
     */
    private String findRejectionFeedback(List<AgentEvent> events, String nodeName) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.HITL_RES) continue;
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            if ("reject".equals(payload.get("action"))) {
                Object fb = payload.get("feedback");
                // 无反馈的驳回也要改变输入哈希强制重跑，否则缓存命中=驳回被静默吞掉
                return fb instanceof String s && !s.isBlank() ? s : "用户驳回了该输出但未说明原因";
            }
            return null; // approved or edit — no feedback injection
        }
        return null;
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize event payload", e);
        }
    }

    private static long nowEpoch() {
        return System.currentTimeMillis() / 1000L;
    }
}
