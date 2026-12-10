package com.huawei.hisi.websocket.team;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 统一 WS 频道的主题注册表（v7.0 M1.11）：topic → 订阅会话集合。
 * 多页面订阅不同主题互不串扰（每个会话只收到自己订阅的主题）。
 */
@Component
public class TeamTopicRegistry {

    private final ConcurrentHashMap<String, Set<WebSocketSession>> topics = new ConcurrentHashMap<>();

    public void subscribe(String topic, WebSocketSession session) {
        topics.computeIfAbsent(topic, k -> new CopyOnWriteArraySet<>()).add(session);
    }

    public void unsubscribe(String topic, WebSocketSession session) {
        Set<WebSocketSession> sessions = topics.get(topic);
        if (sessions != null) {
            sessions.remove(session);
        }
    }

    /** 会话关闭时清理其全部订阅。 */
    public void removeSession(WebSocketSession session) {
        topics.values().forEach(sessions -> sessions.remove(session));
    }

    public Set<WebSocketSession> subscribers(String topic) {
        return topics.getOrDefault(topic, Set.of());
    }
}
