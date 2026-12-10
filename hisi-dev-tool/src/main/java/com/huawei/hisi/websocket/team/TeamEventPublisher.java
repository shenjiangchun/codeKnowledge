package com.huawei.hisi.websocket.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;

/**
 * 团队事件发布（v7.0 M1.11）：向订阅了某主题的会话广播 JSON 载荷。
 * 发送失败只记日志（断连会话由主题注册表在下一次清理）。
 */
@Slf4j
@Component
public class TeamEventPublisher {

    private final TeamTopicRegistry registry;
    private final ObjectMapper objectMapper;

    public TeamEventPublisher(TeamTopicRegistry registry, ObjectMapper objectMapper) {
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    public void publish(String topic, Map<String, Object> payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("[TeamWs] 载荷序列化失败 topic={}", topic, e);
            return;
        }
        for (WebSocketSession session : registry.subscribers(topic)) {
            try {
                if (session.isOpen()) {
                    synchronized (session) {
                        session.sendMessage(new TextMessage(json));
                    }
                }
            } catch (Exception e) {
                log.debug("[TeamWs] 推送失败 topic={} session={}: {}", topic, session.getId(), e.getMessage());
            }
        }
    }
}
