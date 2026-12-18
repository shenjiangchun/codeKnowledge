package com.huawei.hisi.ram.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.contract.SchemaValidator;
import com.huawei.hisi.ram.export.RamSessionMarkdownExporter;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.registry.AgentRegistry;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.workflow.DagExecutor;
import com.huawei.hisi.workflow.DagNode;
import com.huawei.hisi.workflow.ExecutionPolicy;
import com.huawei.hisi.workflow.ExecutionResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * High-level entry point for running the Requirement Analysis Master DAG.
 *
 * <p>{@link #start} creates a fresh session and runs the supplied node list
 * end-to-end. {@link #resume} records the user's clarification response and
 * re-runs the executor; downstream nodes recompute because their input
 * hashes have changed.
 *
 * <p>校验门：末尾的 verify 判 {@code pass=false} 时不再照样「完成」。第一次没过，把阻塞项作为反馈
 * 自动把 implement 重做一次再校验；仍没过就复用人工门（{@code WAITING_HITL} + {@code HITL_REQ}）停在
 * verify 上，等决策人确认接受，或改方案后从某个节点重跑。{@code DagExecutor} 跑完末位节点就置 DONE，
 * 拦截只能做在这一层。
 */
@Slf4j
@Service
public class RequirementAnalysisOrchestrator {

    /** 末尾的校验节点与它前面的实现方案节点。 */
    static final String VERIFY_NODE = "verify";
    static final String IMPLEMENT_NODE = "implement";
    /** 校验没过时停在人工门上：{@code HITL_REQ} 里的种类标记与标题（前端按它区分普通的节点确认）。 */
    static final String GATE_KIND = "verify_rework";
    static final String GATE_TITLE = "校验未通过，需要返工";

    /** verify 门模式（与 RamController 读的是同一个配置）：off 时校验失败只留痕，不返工也不拦。 */
    @Value("${ram.gate.verify-mode:observe}")
    private String verifyGateMode = "observe";

    private final DagExecutor executor;
    private final AgentSessionRepository sessionRepo;
    private final AgentEventRepository eventRepo;
    private final AgentRegistry agentRegistry;
    private final SchemaValidator schemaValidator;
    private final ObjectMapper objectMapper;

    public RequirementAnalysisOrchestrator(DagExecutor executor,
                                           AgentSessionRepository sessionRepo,
                                           AgentEventRepository eventRepo,
                                           AgentRegistry agentRegistry,
                                           SchemaValidator schemaValidator,
                                           ObjectMapper objectMapper) {
        this.executor = executor;
        this.sessionRepo = sessionRepo;
        this.eventRepo = eventRepo;
        this.agentRegistry = agentRegistry;
        this.schemaValidator = schemaValidator;
        this.objectMapper = objectMapper;
    }

    public ExecutionResult start(String userId,
                                 Map<String, Object> userInput,
                                 List<DagNode> nodes) {
        AgentSession session = sessionRepo.save(AgentSession.newRunning(userId, SessionType.DEMAND));
        return start(session, userInput, nodes);
    }

    /**
     * Variant that runs the DAG against a session that was pre-created by the
     * caller (e.g. the REST controller, which needs the long id available
     * synchronously to set up its UUID->id mapping before the async dispatch).
     */
    public ExecutionResult start(long existingSessionId,
                                 Map<String, Object> userInput,
                                 List<DagNode> nodes) {
        return start(sessionRepo.findById(existingSessionId).orElse(null), userInput, nodes);
    }

    private ExecutionResult start(AgentSession session,
                                  Map<String, Object> userInput,
                                  List<DagNode> nodes) {
        long sessionId = session == null ? -1L : session.getId();
        // 首次运行和之后的每次续跑必须用同一套办法拼输入：检查点是按「节点输入」的哈希找回来的，
        // 第一次少一个键、续跑时又多出来，人刚批准的结果就会因哈希对不上被丢弃并重算
        Map<String, Object> input = rebuildInput(session, userInput, collectAllClarifyRounds(sessionId));
        storeInitialInput(sessionId, input);
        return runWithVerifyGate(sessionId, nodes, input, false);
    }

    public ExecutionResult resume(long sessionId,
                                  Map<String, Object> clarifyAnswers,
                                  List<DagNode> nodes) {
        appendClarifyRes(sessionId, clarifyAnswers);
        sessionRepo.updateStatus(sessionId, SessionStatus.RUNNING);
        // Reconstruct the original input (userRequirement, projectHints, etc.)
        // from the event log, then accumulate ALL clarify answers from ALL rounds
        // so the LLM sees the full Q&A history on re-run.
        Map<String, Object> merged = rebuildInput(sessionRepo.findById(sessionId).orElse(null),
                findSessionInitialInput(sessionId), collectAllClarifyRounds(sessionId));
        return runWithVerifyGate(sessionId, nodes, merged, false);
    }

    /**
     * 用首次输入 + 全部澄清问答拼出这次运行的输入；项目路径按会话记录补齐，
     * 保证同一会话每次拼出来的键一致。
     */
    private Map<String, Object> rebuildInput(AgentSession session,
                                             Map<String, Object> initialInput,
                                             List<Map<String, Object>> clarifyRounds) {
        Map<String, Object> merged = new LinkedHashMap<>(initialInput);
        if (!clarifyRounds.isEmpty()) {
            merged.put("clarify_history", clarifyRounds);
        }
        // Override project paths from AgentSession so rerun uses the original project
        if (session != null) {
            injectProjectPaths(session, merged);
        }
        return merged;
    }

    /**
     * Persists the initial user input as a {@code USER_MSG} event so that
     * any later resume (clarify or HITL confirm) can reconstruct it.
     */
    private void storeInitialInput(long sessionId, Map<String, Object> userInput) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("initialInput", userInput == null ? Map.of() : userInput);
        String key = "initial-input-" + sessionId;
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.USER_MSG)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    /**
     * Reconstructs the initial input for a session. Checks three sources
     * in priority order:
     * <ol>
     *   <li>{@code USER_MSG} with {@code initialInput} — new sessions</li>
     *   <li>{@code CLARIFY_REQ} with {@code originalInput} — legacy sessions</li>
     * </ol>
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> findSessionInitialInput(long sessionId) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);

        // Forward scan: USER_MSG with initialInput is typically the first event
        for (AgentEvent ev : events) {
            if (ev.getType() == EventType.USER_MSG) {
                Map<String, Object> payload = parsePayload(ev.getPayload());
                if (payload != null && payload.get("initialInput") instanceof Map<?, ?> init) {
                    return new LinkedHashMap<>((Map<String, Object>) init);
                }
            }
        }

        // Fallback: legacy sessions stored input in CLARIFY_REQ.originalInput
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CLARIFY_REQ) continue;
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload != null && payload.get("originalInput") instanceof Map<?, ?> orig) {
                return new LinkedHashMap<>((Map<String, Object>) orig);
            }
        }

        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parsePayload(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, LinkedHashMap.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Collects ALL clarify Q&A rounds for a session by pairing
     * consecutive CLARIFY_REQ → CLARIFY_RES events in chronological order.
     *
     * <p>Each round map contains:
     * <ul>
     *         <li>{@code questions} — the {@code List<String>} from the CLARIFY_REQ</li>
     *         <li>{@code answers} — the {@code Map<String, Object>} from the CLARIFY_RES</li>
     *         <li>{@code analysis} — the {@code Map<String, Object>} the LLM had already
     *         extracted when it asked (target methods etc.), so later rounds — which run
     *         without tools — can carry the code findings forward instead of losing them</li>
     * </ul>
     *
     * <p>A CLARIFY_REQ without a subsequent CLARIFY_RES (i.e. the most recent
     * unanswered request) is excluded — it represents the pending round whose
     * response triggered this resume.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> collectAllClarifyRounds(long sessionId) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        List<Map<String, Object>> rounds = new ArrayList<>();

        // Pending CLARIFY_REQ waiting for its CLARIFY_RES pair
        List<String> pendingQuestions = null;
        Map<String, Object> pendingAnalysis = null;

        for (AgentEvent ev : events) {
            if (ev.getType() == EventType.CLARIFY_REQ) {
                Map<String, Object> payload = parsePayload(ev.getPayload());
                if (payload != null && payload.get("questions") instanceof List<?> qs) {
                    pendingQuestions = qs.stream()
                            .filter(q -> q instanceof String)
                            .map(q -> (String) q)
                            .toList();
                }
                pendingAnalysis = payload != null && payload.get("partialOutput") instanceof Map<?, ?> partial
                        ? (Map<String, Object>) partial
                        : null;
            } else if (ev.getType() == EventType.CLARIFY_RES && pendingQuestions != null) {
                Map<String, Object> payload = parsePayload(ev.getPayload());
                Map<String, Object> answers = Map.of();
                if (payload != null && payload.get("answers") instanceof Map<?, ?> ans) {
                    answers = (Map<String, Object>) ans;
                }
                Map<String, Object> round = new LinkedHashMap<>();
                round.put("questions", List.copyOf(pendingQuestions));
                round.put("answers", answers);
                if (pendingAnalysis != null && !pendingAnalysis.isEmpty()) {
                    round.put("analysis", pendingAnalysis);
                }
                rounds.add(round);
                pendingQuestions = null;
                pendingAnalysis = null;
            }
        }
        return rounds;
    }

    /**
     * Confirms or rejects a node's output and re-runs the DAG.
     *
     * <ul>
     *   <li><b>approve</b> — the HITL_RES is recorded; on re-run, the confirmed
     *       node cache-hits and the next node starts executing.</li>
     *   <li><b>reject</b> — the HITL_RES carries feedback; {@link DagExecutor}
     *       injects it into the node's input, changing the hash and forcing
     *       a cache miss (re-execute).</li>
     *   <li><b>edit</b> — a new CHECKPOINT with edited output is appended,
     *       cascading cache misses to all downstream nodes.</li>
     * </ul>
     *
     * <p>节点是校验门（verify）时：批准或编辑等于「确认接受阻塞项」，会话照常完成；驳回会转成
     * 实现方案的返工（意见交给 implement，重做后再校验）。
     */
    public ExecutionResult confirmAndResume(long sessionId,
                                             String nodeName,
                                             String action,
                                             String feedback,
                                             Map<String, Object> editedOutput,
                                             List<DagNode> nodes) {
        appendHitlRes(sessionId, nodeName, action, feedback, editedOutput);
        sessionRepo.updateStatus(sessionId, SessionStatus.RUNNING);

        if ("edit".equals(action) && editedOutput != null) {
            overwriteCheckpoint(sessionId, nodeName, editedOutput);
        }

        // 在校验门上选了「驳回」：校验是确定性的，原样再跑一遍还是同样的结论，
        // 所以转成实现方案的返工——意见交给 implement，重做后再校验
        if (VERIFY_NODE.equals(nodeName) && "reject".equals(action)) {
            String reason = feedback == null || feedback.isBlank() ? "决策人在校验门上驳回了方案但未说明原因" : feedback;
            appendHitlRes(sessionId, IMPLEMENT_NODE, "reject", reason, null, false);
            appendNodesCleared(sessionId, List.of(IMPLEMENT_NODE, VERIFY_NODE));
            setRerunFromNode(sessionId, IMPLEMENT_NODE);
        }

        // Reconstruct the SAME input that was used in the last successful DAG
        // run so that already-completed nodes cache-hit on their inputsHash.
        Map<String, Object> fullInput = rebuildInput(sessionRepo.findById(sessionId).orElse(null),
                findSessionInitialInput(sessionId), collectAllClarifyRounds(sessionId));
        return runWithVerifyGate(sessionId, nodes, fullInput, VERIFY_NODE.equals(nodeName));
    }

    // ─────────────────────── 校验门 ───────────────────────

    /** 校验门之后的运行：关掉节点间的确认门（上游要么已经有人确认过，要么是系统自动返工的）。 */
    private static final ExecutionPolicy NO_INTER_NODE_GATE = new ExecutionPolicy(false, false);

    /** 跑一遍，跑完再看末尾的校验有没有过。 */
    private ExecutionResult runWithVerifyGate(long sessionId, List<DagNode> nodes, Map<String, Object> input,
                                              boolean answeringVerifyGate) {
        // 「这次运行本身是不是返工」要看运行前的事件，所以状态在跑之前读
        VerifyGateState state = VerifyGateState.read(eventRepo.findBySessionId(sessionId), this::parsePayload);
        // 自动返工之后，implement 最近的一条人工门记录是系统写的驳回，不需要人再确认一遍；
        // 不关掉节点间的确认门的话，在校验门上点「接受」会绕回 implement 的确认门
        boolean skipGates = answeringVerifyGate || (state.autoReworked() && state.verifyRuns() > 0);
        ExecutionResult result = executor.run(nodes, sessionId, input,
                skipGates ? NO_INTER_NODE_GATE : ExecutionPolicy.DEFAULT);
        ExecutionResult handled = handleVerifyFailure(sessionId, nodes, result, state);
        recordCurrentNode(sessionId, handled.status());
        return handled;
    }

    /** 把当前节点记到会话行上（会话列表页用）。会话行上的 current_node 以前从不更新，一直是 clarify。 */
    private void recordCurrentNode(long sessionId, SessionStatus status) {
        if (status == null) {
            return;
        }
        String node = RamSessionMarkdownExporter.currentNodeOf(
                eventRepo.findBySessionId(sessionId), status, objectMapper);
        sessionRepo.findById(sessionId).ifPresent(s -> {
            if (node != null && !node.equals(s.getCurrentNode())) {
                s.setCurrentNode(node);
                sessionRepo.update(s);
            }
        });
    }

    /**
     * 末尾的校验判 {@code pass=false} 时的处置。
     *
     * <ul>
     *     <li>决策人已经批准或编辑过这份没通过的结论：照常完成。</li>
     *     <li>这是方案的第一次校验：阻塞项作为反馈自动把 implement 重做一次再校验。</li>
     *     <li>返工之后仍没过：停在 verify 的人工门上（{@code WAITING_HITL} + {@code HITL_REQ}）。</li>
     * </ul>
     */
    private ExecutionResult handleVerifyFailure(long sessionId, List<DagNode> nodes,
                                                ExecutionResult result, VerifyGateState state) {
        if (result.status() != SessionStatus.DONE || nodes == null || nodes.isEmpty()
                || !VERIFY_NODE.equals(nodes.get(nodes.size() - 1).name())) {
            return result;
        }
        Map<String, Object> verifyOutput = result.lastNodeOutput();
        if (!Boolean.FALSE.equals(verifyOutput.get("pass")) || "off".equals(verifyGateMode)) {
            return result;
        }
        boolean recomputed = result.executedNodes().contains(VERIFY_NODE);
        if (!recomputed && state.accepted()) {
            return result;
        }
        int attempt = state.verifyRuns() + (recomputed ? 1 : 0);
        // 人工门还挂着、这次也没有新的方案（implement 没重跑）：直接回到人工门，不再返工
        boolean freshPlan = result.executedNodes().contains(IMPLEMENT_NODE) || !state.gatePending();
        if (!state.reworkPending() && freshPlan) {
            return reworkOnce(sessionId, nodes, verifyOutput, attempt);
        }
        return parkAtVerifyGate(sessionId, result, verifyOutput, attempt);
    }

    /** 把校验的阻塞项作为反馈，自动把实现方案重做一次，再校验。 */
    private ExecutionResult reworkOnce(long sessionId, List<DagNode> nodes,
                                       Map<String, Object> verifyOutput, int attempt) {
        List<String> blockers = blockersOf(verifyOutput);
        // DagExecutor 跑完末位节点已经把会话置成 DONE；返工还没开始，先改回运行中，别让前端当成跑完了
        sessionRepo.updateStatus(sessionId, SessionStatus.RUNNING);
        log.info("[RAM][verify-gate] sid={} 第 {} 次校验没通过，阻塞项作为反馈自动返工一次: {}",
                sessionId, attempt, blockers);
        appendHitlRes(sessionId, IMPLEMENT_NODE, "reject", reworkFeedback(blockers, attempt), null, true);
        appendNodesCleared(sessionId, List.of(IMPLEMENT_NODE, VERIFY_NODE));
        // 让 DagExecutor 对 implement 及其下游强制重跑，并跳过 implement 后面那道节点确认门
        setRerunFromNode(sessionId, IMPLEMENT_NODE);
        Map<String, Object> fullInput = rebuildInput(sessionRepo.findById(sessionId).orElse(null),
                findSessionInitialInput(sessionId), collectAllClarifyRounds(sessionId));
        ExecutionResult rerun = executor.run(nodes, sessionId, fullInput, NO_INTER_NODE_GATE);
        // 这一轮 implement 就是在反馈下重做的：再没过就停在人工门
        return handleVerifyFailure(sessionId, nodes, rerun, new VerifyGateState(true, false, false, true, attempt));
    }

    /** 返工之后校验仍没过：复用人工门停在 verify 上，等决策人确认接受或改方案重跑。 */
    private ExecutionResult parkAtVerifyGate(long sessionId, ExecutionResult result,
                                             Map<String, Object> verifyOutput, int attempt) {
        List<String> blockers = blockersOf(verifyOutput);
        // DagExecutor 跑完末位节点已经把会话置成 DONE：先改回等待人工确认，再补人工门事件
        sessionRepo.updateStatus(sessionId, SessionStatus.WAITING_HITL);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", VERIFY_NODE);
        payload.put("output", verifyOutput);
        payload.put("kind", GATE_KIND);
        payload.put("title", GATE_TITLE);
        payload.put("blockers", blockers);
        payload.put("attempt", attempt);
        payload.put("autoReworkDone", true);
        appendHitlReq(sessionId, payload);
        log.info("[RAM][verify-gate] sid={} 第 {} 次校验仍没通过，停在人工门: {}", sessionId, attempt, blockers);
        return new ExecutionResult(sessionId, SessionStatus.WAITING_HITL,
                result.executedNodes(), result.skippedNodes(), verifyOutput);
    }

    /**
     * 运行之前与校验门有关的状态，都从会话事件里读。
     *
     * @param reworkPending implement 被驳回（人工或自动）之后还没有重做过：这次运行本身就是返工
     * @param gatePending    verify 上还挂着一个没人回应的人工门
     * @param accepted       决策人已经批准或编辑过 verify 最近这份结论
     * @param autoReworked   implement 最近的一条人工门记录是校验门自动写的驳回
     * @param verifyRuns     校验已经跑过几次
     */
    private record VerifyGateState(boolean reworkPending, boolean gatePending,
                                   boolean accepted, boolean autoReworked, int verifyRuns) {

        static VerifyGateState read(List<AgentEvent> events, Function<String, Map<String, Object>> parse) {
            boolean reworkPending = false;
            boolean gatePending = false;
            boolean accepted = false;
            boolean autoReworked = false;
            int verifyRuns = 0;
            if (events == null) {
                return new VerifyGateState(false, false, false, false, 0);
            }
            // implement：从后往前找最近的一次驳回。驳回之后已经有检查点，说明返工做过了
            boolean checkpointAfterRejection = false;
            for (int i = events.size() - 1; i >= 0; i--) {
                AgentEvent ev = events.get(i);
                Map<String, Object> payload = parse.apply(ev.getPayload());
                if (payload == null || !IMPLEMENT_NODE.equals(payload.get("nodeName"))) {
                    continue;
                }
                if (ev.getType() == EventType.CHECKPOINT) {
                    checkpointAfterRejection = true;
                } else if (ev.getType() == EventType.HITL_RES) {
                    boolean rejected = "reject".equals(payload.get("action"));
                    reworkPending = rejected && !checkpointAfterRejection;
                    autoReworked = rejected && Boolean.TRUE.equals(payload.get("auto"));
                    break;
                }
            }
            // verify：校验一共跑过几次；最近一次校验之后决策人做了什么（还没回应的门 / 批准或编辑 / 驳回）
            boolean latestFound = false;
            for (int i = events.size() - 1; i >= 0; i--) {
                AgentEvent ev = events.get(i);
                boolean checkpoint = ev.getType() == EventType.CHECKPOINT;
                boolean gateEvent = ev.getType() == EventType.HITL_REQ || ev.getType() == EventType.HITL_RES;
                if (!checkpoint && !gateEvent) {
                    continue;
                }
                Map<String, Object> payload = parse.apply(ev.getPayload());
                if (payload == null || !VERIFY_NODE.equals(payload.get("nodeName"))) {
                    continue;
                }
                if (checkpoint) {
                    verifyRuns++;
                    if (latestFound) {
                        continue;
                    }
                    accepted = Boolean.TRUE.equals(payload.get("edited"));
                } else if (!latestFound) {
                    gatePending = ev.getType() == EventType.HITL_REQ;
                    accepted = ev.getType() == EventType.HITL_RES && !"reject".equals(payload.get("action"));
                }
                latestFound = true;
            }
            return new VerifyGateState(reworkPending, gatePending, accepted, autoReworked, verifyRuns);
        }
    }

    /** 校验输出的阻塞项；一条都没有但确实没过时，用没通过的检查项顶上。 */
    static List<String> blockersOf(Map<String, Object> verifyOutput) {
        List<String> out = new ArrayList<>();
        if (verifyOutput == null) {
            return out;
        }
        if (verifyOutput.get("blockers") instanceof List<?> listed) {
            for (Object b : listed) {
                if (b instanceof String s && !s.isBlank()) {
                    out.add(s);
                }
            }
        }
        if (out.isEmpty() && verifyOutput.get("checks") instanceof List<?> checks) {
            for (Object c : checks) {
                if (c instanceof Map<?, ?> check && Boolean.FALSE.equals(check.get("passed"))) {
                    out.add(check.get("name") + "：" + check.get("detail"));
                }
            }
        }
        return out;
    }

    /** 给实现方案的返工意见：来自自动校验的阻塞项，不是决策人的意见，开头说明来源。 */
    static String reworkFeedback(List<String> blockers, int attempt) {
        StringBuilder sb = new StringBuilder("【自动校验】实现方案没有通过需求分析末尾的自动校验（第 ")
                .append(attempt).append(" 次），阻塞项如下：");
        for (int i = 0; i < blockers.size(); i++) {
            sb.append("\n").append(i + 1).append(". ").append(blockers.get(i));
        }
        sb.append("\n请逐条解决，重做实现方案的步骤、接口变化与验收映射。"
                + "其中每条验收标准都要在 biz_plan.acceptance_mapping 里映射到覆盖它的步骤"
                + "（键用 AC1、AC2…，顺序与澄清阶段的 acceptance_criteria 一致），"
                + "直接受影响的入口都要在 api_changes 里有对应条目。");
        return sb.toString();
    }

    private void setRerunFromNode(long sessionId, String nodeName) {
        sessionRepo.findById(sessionId).ifPresent(s -> {
            s.setRerunFromNode(nodeName);
            sessionRepo.update(s);
        });
    }

    /** 返工时补一条「哪些节点要重跑」的事件，前端据此把这几个节点的状态复位。 */
    private void appendNodesCleared(long sessionId, List<String> clearedNodes) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("clearedNodes", clearedNodes);
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.NODES_CLEARED)
                .payload(toJson(payload))
                .idempotencyKey("nodes-cleared-" + sessionId + "-verify-gate-" + System.nanoTime())
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    private void appendHitlReq(long sessionId, Map<String, Object> payload) {
        String nodeName = String.valueOf(payload.get("nodeName"));
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.HITL_REQ)
                .payload(toJson(payload))
                .idempotencyKey("hitl-req-" + sessionId + "-" + nodeName + "-" + System.nanoTime())
                .circuitState("OK")
                .validatorStatus("FAIL")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    public AgentRegistry getAgentRegistry() {
        return agentRegistry;
    }

    public SchemaValidator getSchemaValidator() {
        return schemaValidator;
    }

    private void appendClarifyRes(long sessionId, Map<String, Object> answers) {
        // Find the latest CLARIFY_REQ roundNo for this session
        Integer roundNo = null;
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            if (events.get(i).getType() == EventType.CLARIFY_REQ && events.get(i).getClarifyRoundNo() != null) {
                roundNo = events.get(i).getClarifyRoundNo();
                break;
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("answers", answers == null ? Map.of() : answers);
        String key = "clarify-res-" + sessionId + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.CLARIFY_RES)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .clarifyRoundNo(roundNo)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    private void appendHitlRes(long sessionId, String nodeName,
                                String action, String feedback,
                                Map<String, Object> editedOutput) {
        appendHitlRes(sessionId, nodeName, action, feedback, editedOutput, false);
    }

    /** @param auto 这条驳回是不是校验门自动发出的（意见来自校验的阻塞项，不是决策人写的） */
    private void appendHitlRes(long sessionId, String nodeName,
                                String action, String feedback,
                                Map<String, Object> editedOutput, boolean auto) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("action", action);
        if (feedback != null) {
            payload.put("feedback", feedback);
        }
        if (editedOutput != null) {
            payload.put("editedOutput", editedOutput);
        }
        if (auto) {
            payload.put("auto", true);
            payload.put("source", VERIFY_NODE);
        }
        String key = "hitl-res-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.HITL_RES)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    /**
     * Appends a new CHECKPOINT with the user-edited output. It keeps the inputsHash
     * of the checkpoint it replaces — the executor looks checkpoints up by the hash
     * of the node's <em>input</em>, so a hash of the edited output would never match
     * and the user's edit would be silently replaced by the original output. Because
     * this node's output changes, every downstream node misses its cache and re-runs.
     */
    private void overwriteCheckpoint(long sessionId, String nodeName,
                                      Map<String, Object> editedOutput) {
        String inputsHash = latestCheckpointHash(sessionId, nodeName);
        if (inputsHash == null) {
            return; // nothing to edit — no checkpoint for this node
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeName", nodeName);
        payload.put("inputsHash", inputsHash);
        payload.put("output", editedOutput);
        payload.put("edited", true);
        String key = "ckpt-edit-" + sessionId + "-" + nodeName + "-" + System.nanoTime();
        AgentEvent ev = AgentEvent.builder()
                .sessionId(sessionId)
                .type(EventType.CHECKPOINT)
                .payload(toJson(payload))
                .idempotencyKey(key)
                .inputsHash(inputsHash)
                .circuitState("OK")
                .validatorStatus("OK")
                .createdAt(System.currentTimeMillis() / 1000L)
                .build();
        eventRepo.append(ev);
    }

    /** inputsHash carried by the newest CHECKPOINT of {@code nodeName}, or null when the node has none. */
    private String latestCheckpointHash(long sessionId, String nodeName) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CHECKPOINT) continue;
            Map<String, Object> payload = parsePayload(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            return payload.get("inputsHash") instanceof String hash ? hash : null;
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

    /**
     * Inject project paths from AgentSession into the input map.
     * Handles JSON array format (e.g. '["/path/a","/path/b"]') or plain string.
     */
    @SuppressWarnings("unchecked")
    private void injectProjectPaths(AgentSession session, Map<String, Object> input) {
        String pp = session.getProjectPaths();
        if (pp == null || pp.isBlank()) return;
        try {
            List<String> paths = objectMapper.readValue(pp, List.class);
            if (!paths.isEmpty()) {
                input.put("project_paths", paths);
                input.put("projectPath", paths.get(0));
            }
        } catch (Exception e) {
            // Not JSON — treat as single path
            input.put("project_paths", List.of(pp));
            input.put("projectPath", pp);
        }
    }
}
