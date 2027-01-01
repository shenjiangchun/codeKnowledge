package com.huawei.hisi.mergeanalysis.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.service.DiffExtractService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisService;
import com.huawei.hisi.mergeanalysis.service.MergeAnalysisQueue;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.service.ReportExportService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import com.huawei.hisi.v8.V8Identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@RestController
@RequestMapping("/api/merge-analysis")
@Slf4j
@DependsOn("ramSchemaInitializer")
public class MergeAnalysisController {

    private static final long SSE_TIMEOUT_MS = 30 * 60 * 1000L;
    private static final long POLL_INTERVAL_MS = 500L;

    private final DiffExtractService diffExtractService;
    private final MergeAnalysisService mergeAnalysisService;
    private final MergeAnalysisQueue mergeAnalysisQueue;
    private final AgentSessionRepository sessionRepository;
    private final AgentEventRepository eventRepository;
    private final ObjectMapper objectMapper;
    private final ReportExportService reportExportService;

    private final Map<String, Long> sessionIdMap = new ConcurrentHashMap<>();
    private final ScheduledExecutorService streamScheduler = Executors.newScheduledThreadPool(2);
    private final long startedAt = System.currentTimeMillis();

    private static final int MAX_SESSION_MAPPINGS = 10_000;

    public MergeAnalysisController(DiffExtractService diffExtractService,
                                   MergeAnalysisService mergeAnalysisService,
                                   MergeAnalysisQueue mergeAnalysisQueue,
                                   AgentSessionRepository sessionRepository,
                                   AgentEventRepository eventRepository,
                                   ObjectMapper objectMapper,
                                   ReportExportService reportExportService) {
        this.diffExtractService = diffExtractService;
        this.mergeAnalysisService = mergeAnalysisService;
        this.mergeAnalysisQueue = mergeAnalysisQueue;
        this.sessionRepository = sessionRepository;
        this.eventRepository = eventRepository;
        this.objectMapper = objectMapper;
        this.reportExportService = reportExportService;
    }
    @PreDestroy
    void shutdown() {
        streamScheduler.shutdownNow();
    }

    @PostConstruct
    void recoverSessionMappings() {
        try {
            for (AgentSession s : sessionRepository.listRecentByUserId("merge-analysis", MAX_SESSION_MAPPINGS)) {
                if (s.getUuid() != null && !s.getUuid().isBlank()) {
                    sessionIdMap.put(s.getUuid(), s.getId());
                }
            }
            log.info("[MergeAnalysis] Recovered {} session mappings from DB", sessionIdMap.size());
        } catch (Exception e) {
            log.warn("[MergeAnalysis] Failed to recover session mappings", e);
        }
    }

    private Long resolveBackendId(String handle) {
        Long id = sessionIdMap.get(handle);
        if (id != null) return id;
        Optional<AgentSession> found = sessionRepository.findByUuid(handle);
        if (found.isPresent()) {
            id = found.get().getId();
            sessionIdMap.put(handle, id);
            return id;
        }
        return null;
    }

    public record DiffRequest(String projectPath, String sourceBranch, String targetBranch, String repoId) {
        public DiffRequest(String projectPath, String sourceBranch, String targetBranch) {
            this(projectPath, sourceBranch, targetBranch, null);
        }
    }
    public record StartRequest(String projectPath, String sourceBranch, String targetBranch,
                               java.util.List<java.util.Map<String, Object>> images, String repoId) {
        public StartRequest(String projectPath, String sourceBranch, String targetBranch,
                            java.util.List<java.util.Map<String, Object>> images) {
            this(projectPath, sourceBranch, targetBranch, images, null);
        }
    }
    /** queuePosition：排队位置——1 = 正在执行；N ≥ 2 = 排队中，前面还有 N-1 个（v6.0 T1.5）。 */
    public record StartResponse(String sessionHandle, int queuePosition) {}
    /** queuePosition：口径同 {@link StartResponse}；null = 不在队列（已结束）。 */
    public record SessionInfo(String status, String currentNode, long lastSeq, Integer queuePosition) {}
    /** 队列快照：是否有会话在执行、等待数量、当前执行中的会话句柄（无则 null）。 */
    public record QueueStatus(boolean running, int waiting, String currentSessionId) {}

    @GetMapping("/branches")
    public ApiResponse<List<String>> listBranches(@RequestParam(required = false) String projectPath,
                                                   @RequestParam(required = false) String repoId) {
        // 2026-12-31 探索：非 git 路径/不存在路径原本抛 RuntimeException → 全局 500「服务内部错误」；
        // 这是调用方给错路径，属于输入错误，转成 400 并保留简短原因。
        try {
            String scope = com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath, repoId);
            List<String> branches = diffExtractService.listBranches(scope);
            return ApiResponse.success(branches);
        } catch (RuntimeException e) {
            return ApiResponse.error(400, "无法读取仓库分支：" + e.getMessage());
        }
    }

    /** 冲突预检（F3）：只做三方合并探测，不解析 diff；开始分析前可以先问一句「这两个分支能不能自动合并」。 */
    @GetMapping("/conflict")
    public ApiResponse<DiffResult.MergeConflict> detectConflict(@RequestParam(required = false) String projectPath,
                                                               @RequestParam(required = false) String repoId,
                                                               @RequestParam String sourceBranch,
                                                               @RequestParam String targetBranch) {
        try {
            String scope = com.huawei.hisi.v8.V8Identity.resolveSingleScope(projectPath, repoId);
            return ApiResponse.success(diffExtractService.detectMergeConflict(scope, sourceBranch, targetBranch));
        } catch (RuntimeException e) {
            return ApiResponse.error(400, "无法读取仓库做冲突预检：" + e.getMessage());
        }
    }

    @PostMapping("/diff")
    public ApiResponse<DiffResult> getDiff(@RequestBody DiffRequest request) {
        try {
            String scope = com.huawei.hisi.v8.V8Identity.resolveSingleScope(request.projectPath(), request.repoId());
            DiffResult result = diffExtractService.extractDiff(
                    scope, request.sourceBranch(), request.targetBranch());
            return ApiResponse.success(result);
        } catch (RuntimeException e) {
            return ApiResponse.error(400, "无法提取分支差异：" + e.getMessage());
        }
    }

    @PostMapping("/sessions")
    public ApiResponse<StartResponse> startSession(@RequestBody StartRequest request) {
        String handle = UUID.randomUUID().toString();
        String scope = com.huawei.hisi.v8.V8Identity.resolveSingleScope(request.projectPath(), request.repoId());
        long id = mergeAnalysisService.createSession(
                scope, request.sourceBranch(), request.targetBranch());
        sessionIdMap.put(handle, id);
        // Store uuid/intent for history list and restart recovery
        // (projectPaths/sourceBranch/targetBranch already set in createSession)
        sessionRepository.findById(id).ifPresent(s -> {
            s.setUuid(handle);
            s.setIntent("合入分析: " + request.sourceBranch() + " → " + request.targetBranch());
            sessionRepository.update(s);
        });
        // v6.0 T1.5：触发改单飞队列（同一时刻只执行一个），立即返回排队位置
        int position = mergeAnalysisQueue.enqueue(id, scope, request.sourceBranch(),
                request.targetBranch(), request.images());
        if (request.images() != null && !request.images().isEmpty()) {
            log.info("[MergeAnalysis][POST /sessions] included {} images in request", request.images().size());
        }
        log.info("[MergeAnalysis][POST /sessions] session {} 已入队，位置 {}", id, position);
        return ApiResponse.success(new StartResponse(handle, position));
    }

    /** 队列状态快照：是否在执行、等待数量、当前执行中的会话句柄（无则 null）。执行状态取自队列自身，不查库推断。 */
    @GetMapping("/queue")
    public ApiResponse<QueueStatus> queueStatus() {
        Long currentId = mergeAnalysisQueue.currentSessionId();
        String current = currentId == null ? null
                : sessionRepository.findById(currentId).map(AgentSession::getUuid).orElse(null);
        return ApiResponse.success(new QueueStatus(currentId != null, mergeAnalysisQueue.waitingCount(), current));
    }

    @GetMapping("/sessions/{sid}")
    public ApiResponse<SessionInfo> getSession(@PathVariable("sid") String handle) {
        Long backendId = resolveBackendId(handle);
        if (backendId == null) {
            return ApiResponse.error(404, "Session not found");
        }
        Optional<AgentSession> session = sessionRepository.findById(backendId);
        if (session.isEmpty()) {
            return ApiResponse.error(404, "Session not found");
        }
        AgentSession s = session.get();
        long lastSeq = eventRepository.findMaxSeq(backendId);
        return ApiResponse.success(new SessionInfo(s.getStatus().name(), s.getCurrentNode(), lastSeq,
                mergeAnalysisQueue.positionOf(backendId)));
    }

    // ---------------------------------------------------------------------
    // POST /sessions/{sid}/confirm — 结论确认门（照 RamController 的 confirm 模式）
    // ---------------------------------------------------------------------

    public record ConfirmRequest(String action, String feedback) {}

    public record ConfirmResponse(boolean accepted, long nextSeq) {}

    @PostMapping("/sessions/{sid}/confirm")
    public ApiResponse<ConfirmResponse> confirm(@PathVariable("sid") String handle,
                                                @RequestBody ConfirmRequest request) {
        Long backendId = resolveBackendId(handle);
        if (backendId == null) {
            return ApiResponse.error(404, "session not found: " + handle);
        }
        MergeAnalysisService.ConfirmOutcome outcome =
                mergeAnalysisService.confirm(backendId, request.action(), request.feedback());
        if (!outcome.ok()) {
            return ApiResponse.error(400, outcome.error());
        }
        if (outcome.rerunFromNode() != null) {
            // 驳回重跑同样走单飞队列：与其它会话串行，不绕过排队
            mergeAnalysisQueue.enqueueRerun(backendId, outcome.rerunFromNode());
        }
        return ApiResponse.success(new ConfirmResponse(true, outcome.nextSeq()));
    }

    @PostMapping("/sessions/{sid}/rerun-from/{nodeName}")
    public ApiResponse<Map<String, Object>> rerunFromNode(
            @PathVariable("sid") String handle,
            @PathVariable("nodeName") String nodeName) {
        Long backendId = resolveBackendId(handle);
        if (backendId == null) {
            return ApiResponse.error(404, "Session not found");
        }
        Optional<AgentSession> sessionOpt = sessionRepository.findById(backendId);
        if (sessionOpt.isEmpty()) {
            return ApiResponse.error(404, "Session not found");
        }

        // 上一次触发还没执行完就再排一次，同一会话会被跑两遍：排队中/执行中一律拒绝
        if (mergeAnalysisQueue.positionOf(backendId) != null) {
            return ApiResponse.error(409, "会话排队中或执行中，请等待本次分析结束");
        }

        AgentSession session = sessionOpt.get();
        session.setRerunFromNode(nodeName);
        session.setStatus(SessionStatus.RUNNING);
        sessionRepository.update(session);

        // Append NODES_CLEARED event
        List<String> clearedNodes = computeMergeClearedNodes(nodeName);
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("clearedNodes", clearedNodes);
            AgentEvent ev = AgentEvent.builder()
                    .sessionId(backendId)
                    .type(com.huawei.hisi.ram.model.EventType.NODES_CLEARED)
                    .payload(objectMapper.writeValueAsString(payload))
                    .idempotencyKey("nodes-cleared-" + backendId + "-" + nodeName + "-" + System.nanoTime())
                    .circuitState("OK")
                    .validatorStatus("OK")
                    .createdAt(System.currentTimeMillis() / 1000L)
                    .build();
            eventRepository.append(ev);
        } catch (Exception e) {
            log.warn("[MergeAnalysis] Failed to append NODES_CLEARED event: {}", e.getMessage());
        }

        long nextSeq = eventRepository.findMaxSeq(backendId);

        // v6.0 T1.5：重跑也走单飞队列（与完整分析共用），返回排队位置
        int position = mergeAnalysisQueue.enqueueRerun(backendId, nodeName);

        return ApiResponse.success(Map.of(
                "rerunFromNode", nodeName,
                "dispatched", true,
                "nextSeq", nextSeq,
                "queuePosition", position));
    }

    private static List<String> computeMergeClearedNodes(String fromNode) {
        String[] order = {"diff_extract", "impact_analysis", "test_scope"};
        int idx = Arrays.asList(order).indexOf(fromNode);
        if (idx < 0) return List.of();
        List<String> result = new ArrayList<>();
        for (int i = idx; i < order.length; i++) result.add(order[i]);
        return result;
    }

    @GetMapping("/sessions/{sid}/stream")
    public SseEmitter stream(@PathVariable("sid") String handle,
                             @RequestParam(value = "afterSeq", required = false) Long afterSeq) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicLong lastSeq = new AtomicLong(afterSeq == null ? 0L : Math.max(0L, afterSeq));

        Runnable tick = () -> {
            try {
                Long backendId = resolveBackendId(handle);
                if (backendId == null) {
                    return;
                }

                List<AgentEvent> events = eventRepository.findBySessionId(backendId);
                for (AgentEvent ev : events) {
                    if (ev.getSeq() <= lastSeq.get()) {
                        continue;
                    }
                    sendEvent(emitter, toSseMap(ev));
                    lastSeq.set(ev.getSeq());
                }

                Optional<AgentSession> session = sessionRepository.findById(backendId);
                if (session.isPresent()) {
                    SessionStatus status = session.get().getStatus();
                    if (status == SessionStatus.DONE) {
                        sendEvent(emitter, syntheticEvent(lastSeq.incrementAndGet(), "RUN_COMPLETED", Map.of()));
                        emitter.complete();
                    } else if (status == SessionStatus.FAILED) {
                        sendEvent(emitter, syntheticEvent(lastSeq.incrementAndGet(), "RUN_FAILED", Map.of()));
                        emitter.complete();
                    } else if (status == SessionStatus.WAITING_CONFIRM) {
                        // 结论已产出、等人确认：把确认门事件发出去再关流，前端据此切到确认面板
                        sendEvent(emitter, syntheticEvent(lastSeq.incrementAndGet(), "HITL_REQUIRED",
                                Map.of("nodeName", MergeAnalysisService.FINAL_GATE_NODE)));
                        emitter.complete();
                    }
                }
            } catch (ClientGoneException e) {
                log.debug("SSE client gone for merge-analysis handle {}", handle);
                try { emitter.complete(); } catch (Exception ignored) {}
            } catch (Exception e) {
                log.warn("SSE tick failed for merge-analysis handle {}", handle, e);
                emitter.completeWithError(e);
            }
        };

        var future = streamScheduler.scheduleAtFixedRate(tick, 0L, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(() -> future.cancel(true));
        emitter.onError(t -> future.cancel(true));
        return emitter;
    }

    // ──────────────── History & Events ────────────────

    public record SessionSummary(
            String sessionId, String status, String currentNode,
            String intent, String projectPaths,
            String sourceBranch, String targetBranch,
            long createdAt, long updatedAt) {}

    @GetMapping("/sessions")
    public ApiResponse<List<SessionSummary>> listSessions(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        List<SessionSummary> out = new ArrayList<>();
        for (AgentSession s : sessionRepository.listRecentByUserId("merge-analysis", limit)) {
            String intentText = s.getIntent();
            if (intentText != null && intentText.length() > 80) {
                intentText = intentText.substring(0, 80) + "...";
            }
            out.add(new SessionSummary(
                    s.getUuid(),
                    s.getStatus() != null ? s.getStatus().name() : null,
                    s.getCurrentNode(),
                    intentText,
                    s.getProjectPaths(),
                    s.getSourceBranch(),
                    s.getTargetBranch(),
                    s.getCreatedAt() * 1000L,
                    s.getUpdatedAt() * 1000L));
        }
        return ApiResponse.success(out);
    }

    @GetMapping("/sessions/{sid}/events")
    public ApiResponse<List<Map<String, Object>>> listEvents(@PathVariable("sid") String handle) {
        Long backendId = resolveBackendId(handle);
        if (backendId == null) {
            return ApiResponse.error(404, "Session not found");
        }
        List<AgentEvent> events = eventRepository.findBySessionId(backendId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentEvent ev : events) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seq", ev.getSeq());
            row.put("type", ev.getType() == null ? null : ev.getType().name());
            row.put("payload", parseJsonPayload(ev.getPayload()));
            row.put("createdAt", ev.getCreatedAt() * 1000L);
            out.add(row);
        }
        return ApiResponse.success(out);
    }

    // ──────────────── SSE helpers ────────────────

    private void sendEvent(SseEmitter emitter, Map<String, Object> payload) {
        try {
            emitter.send(SseEmitter.event().data(payload));
        } catch (IOException e) {
            throw new ClientGoneException(e);
        } catch (IllegalStateException e) {
            throw new ClientGoneException(e);
        }
    }

    private static final class ClientGoneException extends RuntimeException {
        ClientGoneException(Throwable cause) { super(cause); }
    }

    private Map<String, Object> toSseMap(AgentEvent ev) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("seq", ev.getSeq());
        out.put("type", ev.getType() == null ? null : ev.getType().name());
        out.put("payload", parseJsonPayload(ev.getPayload()));
        return out;
    }

    private Map<String, Object> syntheticEvent(long seq, String type, Map<String, Object> data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("seq", seq);
        out.put("type", type);
        out.put("payload", data);
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonPayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(payload, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of("raw", payload);
        }
    }

    // ──────────────── Export ────────────────

    /**
     * 导出合入分析报告为 Markdown 文件
     *
     * @param handle 会话 UUID
     * @return Markdown 文件字节流
     */
    @GetMapping("/sessions/{sid}/export/md")
    public ResponseEntity<byte[]> exportReportMd(@PathVariable("sid") String handle) {
        Long backendId = resolveBackendId(handle);
        if (backendId == null) {
            return ResponseEntity.status(404)
                    .body(("Session not found: " + handle).getBytes(StandardCharsets.UTF_8));
        }

        try {
            String mdContent = reportExportService.exportMergeReportAsMd(handle);
            String filename = "merge-report-" + handle + ".md";
            
            return ResponseEntity.ok()
                    .header("Content-Disposition", "attachment; filename=\"" + filename + "\"")
                    .contentType(MediaType.parseMediaType("text/markdown"))
                    .body(mdContent.getBytes(StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404)
                    .body(e.getMessage().getBytes(StandardCharsets.UTF_8));
        }
    }
}
