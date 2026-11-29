package com.huawei.hisi.ram.nodes;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从会话事件里读「节点最新检查点输出」与「初始输入」——供 {@link VerifyInputAssembler}
 * 与 {@link ImplementNode} 装配输入用。与 {@code RamController.findLatestCheckpointOutput}
 * 同口径，但独立成可注入组件（节点本身不依赖控制器）。
 */
@Component
public class CheckpointReader {

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final AgentEventRepository eventRepo;
    private final ObjectMapper objectMapper;

    public CheckpointReader(AgentEventRepository eventRepo, ObjectMapper objectMapper) {
        this.eventRepo = eventRepo;
        this.objectMapper = objectMapper;
    }

    /** 某节点最新一条 CHECKPOINT 的 output；没有则返回 null。 */
    public Map<String, Object> latestOutput(long sessionId, String nodeName) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CHECKPOINT) continue;
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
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

    /** 会话初始输入（USER_MSG.initialInput）；没有则返回空 Map。 */
    public Map<String, Object> initialInput(long sessionId) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (AgentEvent ev : events) {
            if (ev.getType() != EventType.USER_MSG) continue;
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload != null && payload.get("initialInput") instanceof Map<?, ?> init) {
                Map<String, Object> result = new LinkedHashMap<>();
                init.forEach((k, v) -> result.put(String.valueOf(k), v));
                return result;
            }
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return null;
        }
    }
}
