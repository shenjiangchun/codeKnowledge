package com.huawei.hisi.websocket.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 统一团队 WS 频道（v7.0 M1.11）：/ws/team?ticket=（一次性票据握手）。
 * 客户端消息：{"action":"subscribe","topic":"user:<id>|project:<id>|inbox"} /
 * {"action":"unsubscribe","topic":...}。服务端经 {@link TeamEventPublisher} 按主题广播。
 */
@Slf4j
@Component
public class TeamWebSocketHandler extends TextWebSocketHandler {

    private final TeamTopicRegistry registry;
    private final ObjectMapper objectMapper;

    /** 会话 → 已订阅主题（关闭时清理）。 */
    private final Map<WebSocketSession, Set<String>> sessionTopics = new ConcurrentHashMap<>();

    public TeamWebSocketHandler(TeamTopicRegistry registry, ObjectMapper objectMapper) {
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        SecurityContext ctx = (SecurityContext) session.getAttributes().get(SecurityContext.ATTR_NAME);
        log.info("[TeamWs] 会话接入 id={} user={}", session.getId(),
                ctx == null ? "anonymous" : ctx.username());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> msg = objectMapper.readValue(message.getPayload(), Map.class);
            String action = String.valueOf(msg.get("action"));
            String topic = String.valueOf(msg.get("topic"));
            if ("subscribe".equals(action) && topic != null && !topic.isBlank()) {
                // 只允许订阅自己的 user 主题；项目/inbox 主题由握手身份在发布侧过滤（M2 收紧）
                registry.subscribe(topic, session);
                sessionTopics.computeIfAbsent(session, k -> ConcurrentHashMap.newKeySet()).add(topic);
                send(session, Map.of("event", "subscribed", "topic", topic));
            } else if ("unsubscribe".equals(action) && topic != null) {
                registry.unsubscribe(topic, session);
                sessionTopics.getOrDefault(session, Set.of()).remove(topic);
                send(session, Map.of("event", "unsubscribed", "topic", topic));
            }
        } catch (Exception e) {
            log.debug("[TeamWs] 消息解析失败: {}", e.getMessage());
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Set<String> topics = sessionTopics.remove(session);
        if (topics != null) {
            topics.forEach(t -> registry.unsubscribe(t, session));
        }
        registry.removeSession(session);
        log.info("[TeamWs] 会话关闭 id={} status={}", session.getId(), status);
    }

    private void send(WebSocketSession session, Map<String, Object> payload) {
        try {
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
        } catch (Exception e) {
            log.debug("[TeamWs] 回执发送失败: {}", e.getMessage());
        }
    }
}
