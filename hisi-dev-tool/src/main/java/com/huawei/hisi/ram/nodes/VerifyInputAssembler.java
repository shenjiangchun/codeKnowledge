package com.huawei.hisi.ram.nodes;

import com.huawei.hisi.ram.model.AgentSession;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 装配 verify 节点的真实输入：verify 的输入不是 implement 的输出，而是
 * impact/implement 两个检查点输出 + 意图 + 验收标准的并集（DagExecutor 纯管道
 * 语义下这些键全部缺失，历史上 verify 六项检查在空输入上恒真通过）。
 *
 * <p>键名与 {@code VerifyNode.execute} 读取的键一致：{@code implement}、
 * {@code impact}、{@code acceptance_criteria}、{@code intent}、{@code projectPath}。
 */
@Component
public class VerifyInputAssembler {

    private final CheckpointReader reader;
    private final AgentSessionRepository sessionRepo;

    public VerifyInputAssembler(CheckpointReader reader, AgentSessionRepository sessionRepo) {
        this.reader = reader;
        this.sessionRepo = sessionRepo;
    }

    /**
     * @param sessionId      会话 ID
     * @param previousOutput 管道语义下的输入（implement 的输出，作为兜底）
     */
    public Map<String, Object> assemble(long sessionId, Map<String, Object> previousOutput) {
        Map<String, Object> clarify = reader.latestOutput(sessionId, "clarify");
        Map<String, Object> impact = reader.latestOutput(sessionId, "impact");
        Map<String, Object> implement = reader.latestOutput(sessionId, "implement");

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("implement", implement != null ? implement : safeMap(previousOutput));
        input.put("impact", impact != null ? impact : Map.of());
        input.put("intent", clarify == null ? "" : stringOf(clarify.get("intent")));
        input.put("acceptance_criteria", clarify == null ? List.of()
                : listOf(clarify.get("acceptance_criteria")));
        input.put("projectPath", projectPath(sessionId));

        // 保留拒绝反馈等管道侧注入的键
        if (previousOutput != null) {
            for (Map.Entry<String, Object> e : previousOutput.entrySet()) {
                input.putIfAbsent(e.getKey(), e.getValue());
            }
        }
        return input;
    }

    private String projectPath(long sessionId) {
        Map<String, Object> initial = reader.initialInput(sessionId);
        Object pp = initial.get("project_path");
        if (pp instanceof String s && !s.isBlank()) return s;
        Object hints = initial.get("projectHints");
        if (hints instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof String s && !s.isBlank()) {
            return s;
        }
        return sessionRepo.findById(sessionId).map(AgentSession::getProjectPaths).orElse(null);
    }

    private static Map<String, Object> safeMap(Map<String, Object> m) {
        return m == null ? Map.of() : m;
    }

    private static String stringOf(Object o) {
        return o instanceof String s ? s : "";
    }

    private static List<String> listOf(Object o) {
        if (o instanceof List<?> list) {
            return list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return List.of();
    }
}
