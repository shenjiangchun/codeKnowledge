package com.huawei.hisi.ram.chat;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.ram.chat.dto.*;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.model.SessionStatus;
import com.huawei.hisi.ram.model.SessionType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.huawei.hisi.v8.V8Identity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/ram/chat")
@RequiredArgsConstructor
public class RamChatController {

    private final AgentSessionRepository sessionRepository;
    private final AgentEventRepository eventRepository;
    private final RamChatOrchestrator orchestrator;
    private final ObjectMapper objectMapper;
    private final TurnRegistry turnRegistry;
    private final RamChatWebSocketHandler wsHandler;

    @PostMapping("/sessions")
    public ApiResponse<CreateSessionResponse> createSession(@RequestBody CreateSessionRequest request) {
        if (request == null || request.projectPaths() == null || request.projectPaths().isEmpty()) {
            return ApiResponse.error(400, "projectPaths is required");
        }

        java.util.List<String> projectPaths = com.huawei.hisi.v8.V8Identity.resolveTokens(request.projectPaths());
        if (projectPaths.isEmpty()) {
            return ApiResponse.error(400, "projectPaths is required");
        }
        AgentSession session = AgentSession.newRunning("ram-chat", SessionType.STATUS);
        String displayPath = projectPaths.get(0);
        session.setIntent("RAM 对话: " + (request.projectName() != null ? request.projectName() : displayPath));
        try {
            session.setProjectPaths(objectMapper.writeValueAsString(projectPaths));
        } catch (Exception ignored) {}

        AgentSession saved = sessionRepository.save(session);
        log.info("[RamChatController] created sessionId={} projectPaths={}",
                saved.getId(), projectPaths);

        // If initialQuestion provided, start the first turn in the background. Running it inline
        // held the HTTP thread for the whole multi-tool turn (measured ~160 s on a real repo), past
        // the frontend's 120 s axios timeout: the caller saw "创建分析会话失败" while the session
        // had in fact been created and later answered. Same shape as POST /{sid}/messages.
        if (request.initialQuestion() != null && !request.initialQuestion().isBlank()) {
            orchestrator.startTurnAsync(saved.getId(), request.initialQuestion(), projectPaths);
        }

        return ApiResponse.success(new CreateSessionResponse(
                String.valueOf(saved.getId()),
                displayPath,
                request.projectName()
        ));
    }

    @PostMapping("/{sid}/messages")
    public ApiResponse<SendMessageResponse> sendMessage(
            @PathVariable String sid,
            @RequestBody SendMessageRequest request) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            return ApiResponse.error(400, "text is required");
        }
        Long id = parseSid(sid);
        if (id == null) return ApiResponse.error(400, "invalid session id: " + sid);

        AgentSession session = sessionRepository.findById(id).orElse(null);
        if (session == null) {
            return ApiResponse.error(404, "session not found: " + sid);
        }

        List<String> projectPaths = extractProjectPaths(session);
        if (projectPaths.isEmpty()) {
            return ApiResponse.error(400, "session has no projectPath");
        }

        // Async: return immediately with turnId; streaming reaches the client via WebSocket.
        // The previous synchronous call to orchestrator.runTurn(...) blocked the HTTP thread
        // for the full multi-tool turn, exceeding the frontend's 120s axios timeout.
        String turnId = orchestrator.startTurnAsync(id, request.text(), projectPaths);
        return ApiResponse.success(new SendMessageResponse(
                turnId,
                "STARTED",
                null
        ));
    }

    @GetMapping("/{sid}/events")
    public ApiResponse<List<ChatEventDto>> getEvents(@PathVariable String sid) {
        Long id = parseSid(sid);
        if (id == null) return ApiResponse.error(400, "invalid session id: " + sid);
        List<AgentEvent> events = eventRepository.findBySessionId(id);
        List<ChatEventDto> dtos = events.stream()
                .map(e -> new ChatEventDto(
                        e.getId(),
                        e.getSessionId(),
                        e.getSeq(),
                        e.getType(),
                        e.getPayload(),
                        e.getCreatedAt()))
                .toList();
        return ApiResponse.success(dtos);
    }

    @GetMapping("/sessions")
    public ApiResponse<List<SessionSummaryDto>> listSessions(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        String username = ctx == null ? null : ctx.username();
        List<AgentSession> sessions = sessionRepository.listRecentBySessionType("STATUS", 50);
        // P4 轮 P2（2026-12-18 体验轮）：会话列表之前返回全部用户的历史会话且无归属标识——
        // 管理员看全部；其他人只看自己发起的（与 RAM 会话列表同口径）
        if (ctx == null || !ctx.isAdmin()) {
            sessions = sessions.stream()
                    .filter(s -> username != null && username.equals(s.getUserId()))
                    .toList();
        }
        return ApiResponse.success(sessions.stream()
                .map(s -> new SessionSummaryDto(
                        String.valueOf(s.getId()),
                        extractProjectName(s),
                        extractProjectPaths(s).stream().findFirst().orElse(""),
                        s.getIntent(),
                        s.getStatus() != null ? s.getStatus().name() : "UNKNOWN",
                        s.getCreatedAt(),
                        s.getUpdatedAt(),
                        eventRepository.countBySessionId(s.getId())
                ))
                .toList());
    }

    @PatchMapping("/{sid}/title")
    public ApiResponse<Void> renameSession(@PathVariable String sid, @RequestBody Map<String, String> body) {
        String title = body.get("title");
        if (title == null || title.isBlank()) {
            return ApiResponse.error(400, "title is required");
        }
        Long id = parseSid(sid);
        if (id == null) return ApiResponse.error(400, "invalid session id: " + sid);
        sessionRepository.findById(id).ifPresent(s -> {
            s.setIntent(title);
            sessionRepository.update(s);
        });
        return ApiResponse.success(null);
    }

    @DeleteMapping("/{sid}")
    public ApiResponse<Void> deleteSession(@PathVariable String sid) {
        Long id = parseSid(sid);
        if (id == null) return ApiResponse.error(400, "invalid session id: " + sid);
        sessionRepository.updateStatus(id, SessionStatus.ARCHIVED);
        return ApiResponse.success(null);
    }

    /**
     * Inject a user message mid-turn. If a turn is currently streaming, interrupts it,
     * persists a {@code TURN_INTERRUPTED} event with the partial text, pushes it over
     * the WebSocket, then starts a new turn with the injected content.
     *
     * <p>Returns 202 on success, 400 for validation errors, 404 if session is missing,
     * and 500 if serializing the interrupt payload fails.
     */
    @PostMapping("/{sid}/inject")
    public ResponseEntity<?> inject(@PathVariable String sid, @RequestBody InjectRequest request) {
        if (request == null || request.content() == null || request.content().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "content is required"));
        }
        Long id = parseSid(sid);
        if (id == null) return ResponseEntity.badRequest().body(Map.of("error", "invalid session id: " + sid));

        AgentSession session = sessionRepository.findById(id).orElse(null);
        if (session == null) {
            return ResponseEntity.status(404).body(Map.of("error", "session not found: " + sid));
        }

        List<String> projectPaths = extractProjectPaths(session);
        if (projectPaths.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "session has no projectPath"));
        }

        try {
            orchestrator.injectAndContinue(id, request.content(), projectPaths);
        } catch (IllegalStateException e) {
            log.error("Failed to inject for session {}: {}", sid, e.getMessage());
            return ResponseEntity.status(500).body(Map.of("error", "internal_error"));
        }
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/{sid}/interrupt")
    public ResponseEntity<?> interrupt(@PathVariable String sid) {
        Long id = parseSid(sid);
        if (id == null) return ResponseEntity.badRequest().body(Map.of("error", "invalid session id: " + sid));
        var maybe = turnRegistry.interrupt(id);
        if (maybe.isEmpty()) {
            return ResponseEntity.ok(Map.of("interrupted", false));
        }
        TurnRegistry.InterruptResult res = maybe.get();
        String payload;
        try {
            payload = objectMapper.writeValueAsString(Map.of(
                    "turnId", res.turnId(),
                    "partialText", res.partialText(),
                    "reason", "user_interrupt"
            ));
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize interrupt payload for session {}: {}", sid, e.getMessage());
            return ResponseEntity.status(500).body(Map.of("error", "internal_error"));
        }
        AgentEvent ev = eventRepository.append(AgentEvent.turnInterrupted(
                id, 0L, res.turnId(), payload, "interrupt-" + res.turnId())); // seq assigned by repository on append

        Map<String, Object> wsPayload = new LinkedHashMap<>();
        wsPayload.put("type", "turn_interrupted");
        wsPayload.put("turnId", res.turnId());
        wsPayload.put("partialText", res.partialText());
        wsPayload.put("sessionId", id);
        wsPayload.put("eventId", ev != null ? ev.getId() : null);
        wsPayload.put("seq", ev != null ? ev.getSeq() : null);
        wsPayload.put("createdAt", ev != null ? ev.getCreatedAt() : System.currentTimeMillis() / 1000L);
        wsHandler.pushEvent(id, wsPayload);

        return ResponseEntity.accepted().body(Map.of(
                "interrupted", true,
                "turnId", res.turnId(),
                "partialText", res.partialText()
        ));
    }

    /** Parse a sid path variable to Long; returns null on parse failure so callers can return 400. */
    private static Long parseSid(String sid) {
        if (sid == null || sid.isBlank()) return null;
        try { return Long.parseLong(sid); } catch (NumberFormatException e) { return null; }
    }

    @SuppressWarnings("unchecked")
    private List<String> extractProjectPaths(AgentSession session) {
        if (session.getProjectPaths() == null) return List.of();
        try {
            return objectMapper.readValue(session.getProjectPaths(), List.class);
        } catch (Exception e) {
            return List.of();
        }
    }

    private String extractProjectName(AgentSession session) {
        if (session.getIntent() == null) return "";
        int idx = session.getIntent().indexOf(":");
        return idx > 0 ? session.getIntent().substring(idx + 1).trim() : session.getIntent();
    }
}
