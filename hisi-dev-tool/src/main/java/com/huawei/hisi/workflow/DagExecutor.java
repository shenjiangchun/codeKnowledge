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
 *   <li>If the node's <em>newest</em> prior {@code CHECKPOINT} event for the same
 *       {@code (sessionId, nodeName)} carries the same {@code inputsHash}, its cached
 *       output is reused and the node is reported as <em>skipped</em>. Superseded
 *       checkpoints (rejected, edited-over, or stale because an upstream output
 *       changed) are never reused, even when their hash happens to match. A version
 *       produced under rejection feedback is recognised by hashing the input with
 *       that same feedback, so approving the redone version keeps it.</li>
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

            // 驳回之后还没重做的：意见进输入 → 哈希变了 → 缓存必然不命中 → 重新执行
            String pendingFeedback = findPendingRejectionFeedback(sessionEvents, node.name());
            if (pendingFeedback != null) {
                input = new LinkedHashMap<>(input);
                input.put("hitl_feedback", pendingFeedback);
                log.info("[DagExecutor] sid={} node={} injecting rejection feedback",
                        sessionId, node.name());
            }

            String inputsHash = InputsHasher.hash(input);

            // Skip cache lookup when bootstrap or force-rerun is active.
            // 缓存只认这个节点「最新」的一份检查点（2026-12-15 修复）：以前是拿输入哈希去匹配任意一份旧检查点，
            // 于是「驳回 → 重做 → 批准」之后，决策人批准的是重做版，这里却按原始输入的哈希捞回了被驳回的那一版，重做版被丢掉。
            Map<String, Object> cached = (isFirstRun || forceRerun) ? null
                    : findCurrentCheckpointOutput(sessionEvents, node.name(), inputsHash, input, pendingFeedback != null ? null
                            : feedbackUnderLatestCheckpoint(sessionEvents, node.name()));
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

    /**
     * 节点「最新」那份检查点的输出；哈希对不上（或这个节点还没有检查点）返回 null。
     *
     * <p>只看最新的一份：更早的检查点都是被取代的版本（被驳回、被编辑、因上游变化而过期），
     * 哈希碰巧对上也不能用。</p>
     *
     * <p>{@code feedbackUsed} 是「做这份检查点时注入的驳回意见」。重做版的哈希是带着意见算的，
     * 决策人批准之后这里拿到的是不带意见的原始输入，所以要再按带意见的输入算一次哈希来认它。</p>
     */
    private Map<String, Object> findCurrentCheckpointOutput(List<AgentEvent> events,
                                                            String nodeName,
                                                            String inputsHash,
                                                            Map<String, Object> input,
                                                            String feedbackUsed) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CHECKPOINT) {
                continue;
            }
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            boolean matches = inputsHash.equals(payload.get("inputsHash"));
            if (!matches && feedbackUsed != null) {
                Map<String, Object> withFeedback = new LinkedHashMap<>(input);
                withFeedback.put("hitl_feedback", feedbackUsed);
                matches = InputsHasher.hash(withFeedback).equals(payload.get("inputsHash"));
            }
            if (!matches) {
                return null;
            }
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

    /**
     * 驳回之后还没重做的意见：这个节点最新一份检查点之后，最近一次人工门结论是「驳回」。
     * 批准、编辑，或者之后又重做过了（有了新的检查点），都算没有待处理的驳回。
     */
    private String findPendingRejectionFeedback(List<AgentEvent> events, String nodeName) {
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.HITL_RES && ev.getType() != EventType.CHECKPOINT) continue;
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            if (ev.getType() == EventType.CHECKPOINT) {
                return null;
            }
            if ("reject".equals(payload.get("action"))) {
                Object fb = payload.get("feedback");
                // 无反馈的驳回也要改变输入哈希强制重跑，否则缓存命中=驳回被静默吞掉
                return fb instanceof String s && !s.isBlank() ? s : "用户驳回了该输出但未说明原因";
            }
            return null; // approved or edit — no feedback injection
        }
        return null;
    }

    /**
     * 节点最新一份检查点是在哪条驳回意见下做出来的；不是重做版返回 null。
     * 只往回看到上一份「执行出来」的检查点为止；决策人编辑后覆盖上去的检查点（edited）沿用被编辑那一版的输入，跳过不停。
     */
    private String feedbackUnderLatestCheckpoint(List<AgentEvent> events, String nodeName) {
        boolean seenCheckpoint = false;
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.HITL_RES && ev.getType() != EventType.CHECKPOINT) continue;
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            if (ev.getType() == EventType.CHECKPOINT) {
                if (Boolean.TRUE.equals(payload.get("edited"))) {
                    continue;
                }
                if (seenCheckpoint) {
                    return null;
                }
                seenCheckpoint = true;
                continue;
            }
            if (seenCheckpoint && "reject".equals(payload.get("action"))) {
                Object fb = payload.get("feedback");
                return fb instanceof String s && !s.isBlank() ? s : "用户驳回了该输出但未说明原因";
            }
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
