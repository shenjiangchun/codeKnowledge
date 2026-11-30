package com.huawei.hisi.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.ram.model.AgentEvent;
import com.huawei.hisi.ram.model.EventType;
import com.huawei.hisi.ram.repository.AgentEventRepository;
import com.huawei.hisi.workbench.model.WorkbenchFixRun;
import com.huawei.hisi.workbench.repository.WorkbenchFixRunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测台服务：回放模式（零算力）。
 *
 * <ul>
 *   <li>{@link #runSuite}：对启用用例逐条回放历史检查点，跑确定性打分器，写
 *       {@code eval_run}/{@code eval_case_result}。golden 漂移的用例标 STALE_GOLDEN
 *       而非记 0 分。</li>
 *   <li>{@link #collectCandidates}：从历史会话挑黄金集候选——人工批准（HITL_RES
 *       approve）或人工编辑（CHECKPOINT edited=true）的 impact/implement 输出。
 *       approve 只代表放行、不代表正确，所以候选必须人工确认后才转成用例；
 *       e2e 流量（项目路径含 test-projects）单独标注。</li>
 * </ul>
 */
@Service
public class EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalService.class);

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private final EvalRepository repo;
    private final AgentEventRepository eventRepo;
    private final WorkbenchFixRunRepository fixRunRepo;
    private final EvalScorers scorers;
    private final KgProbe kgProbe;
    private final ObjectMapper objectMapper;

    public EvalService(EvalRepository repo, AgentEventRepository eventRepo,
                       WorkbenchFixRunRepository fixRunRepo, EvalScorers scorers,
                       KgProbe kgProbe, ObjectMapper objectMapper) {
        this.repo = repo;
        this.eventRepo = eventRepo;
        this.fixRunRepo = fixRunRepo;
        this.scorers = scorers;
        this.kgProbe = kgProbe;
        this.objectMapper = objectMapper;
    }

    /** 回放一个套件：逐用例打分并落库。 */
    public Map<String, Object> runSuite(String suite) {
        long now = System.currentTimeMillis() / 1000L;
        long runId = repo.insertRun(suite, "REPLAY", now, "{}");
        int scored = 0;
        int stale = 0;
        int errors = 0;
        try {
            for (Map<String, Object> c : repo.listCases(suite)) {
                try {
                    long caseId = ((Number) c.get("id")).longValue();
                    Map<String, Object> golden = parse(str(c.get("golden_json")));
                    String projectPath = str(c.get("project_path"));
                    Map<String, Object> score;
                    Boolean passed;
                    String status;
                    if ("WB_FIX".equals(c.get("kind"))) {
                        score = replayFix(c);
                        passed = (Boolean) score.get("pipeline_self_consistency");
                        status = "SCORED";
                    } else {
                        Map<String, Object> verify = latestCheckpoint(str(c.get("source_session_id")), "verify");
                        score = scorers.scoreImpact(projectPath, golden, verify, kgProbe);
                        if (Boolean.TRUE.equals(score.get("stale"))) {
                            status = "STALE_GOLDEN";
                            passed = null;
                            stale++;
                        } else {
                            status = "SCORED";
                            passed = null; // 首版回放不给通过/失败裁决，指标如实呈现
                        }
                    }
                    repo.insertResult(runId, caseId, toJson(score), passed, status, now);
                    if ("SCORED".equals(status)) scored++;
                } catch (Exception e) {
                    errors++;
                    log.warn("[Eval] 用例 {} 打分失败: {}", c.get("case_key"), e.getMessage());
                }
            }
            repo.finishRun(runId, System.currentTimeMillis() / 1000L, "DONE");
        } catch (Exception e) {
            repo.finishRun(runId, System.currentTimeMillis() / 1000L, "FAILED");
            throw e;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("runId", runId);
        out.put("suite", suite);
        out.put("scored", scored);
        out.put("staleGolden", stale);
        out.put("errors", errors);
        return out;
    }

    /** WB_FIX 回放：读运行行终态 + tests/e2e 检查点。source_session_id = workbench_fix_run.id。 */
    private Map<String, Object> replayFix(Map<String, Object> c) {
        String source = str(c.get("source_session_id"));
        Map<String, Object> score = new LinkedHashMap<>();
        if (source != null && !source.isBlank()) {
            WorkbenchFixRun run = fixRunRepo.findById(Long.parseLong(source)).orElse(null);
            if (run != null) {
                String sid = run.getSessionId() == null ? null : String.valueOf(run.getSessionId());
                Map<String, Object> tests = latestCheckpoint(sid, "tests");
                Map<String, Object> e2e = latestCheckpoint(sid, "e2e");
                score = scorers.scoreFix(run.getStatus(),
                        tests == null ? null : (Boolean) tests.get("passed"),
                        e2e == null ? null : (Boolean) e2e.get("passed"));
                score.put("runId", run.getId());
            }
        }
        return score;
    }

    /** 扫历史会话挑候选：approve 的 impact/implement 输出 + edited 的检查点。 */
    public Map<String, Object> collectCandidates() {
        int added = 0;
        long now = System.currentTimeMillis() / 1000L;
        List<AgentEvent> hitls = eventRepo.findByType(EventType.HITL_RES, 2000);
        for (AgentEvent ev : hitls) {
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload == null) continue;
            String node = str(payload.get("nodeName"));
            if (!"impact".equals(node) && !"implement".equals(node)) continue;
            if (!"approve".equals(payload.get("action"))) continue;
            Map<String, Object> output = latestCheckpoint(String.valueOf(ev.getSessionId()), node);
            if (output == null) continue;
            added += upsertCandidate(ev.getSessionId(), node, output, false, now);
        }
        List<AgentEvent> checkpoints = eventRepo.findByType(EventType.CHECKPOINT, 2000);
        for (AgentEvent ev : checkpoints) {
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload == null || !Boolean.TRUE.equals(payload.get("edited"))) continue;
            String node = str(payload.get("nodeName"));
            if (!"impact".equals(node) && !"implement".equals(node)) continue;
            if (payload.get("output") instanceof Map<?, ?> out) {
                Map<String, Object> output = new LinkedHashMap<>();
                out.forEach((k, v) -> output.put(String.valueOf(k), v));
                added += upsertCandidate(ev.getSessionId(), node, output, true, now);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("added", added);
        return out;
    }

    private int upsertCandidate(long sessionId, String node, Map<String, Object> output,
                                boolean edited, long now) {
        if (!"impact".equals(node)) return 0; // 首版只收 impact 候选（golden 语义最明确）
        Map<String, Object> golden = StableKeys.fromImpactOutput(output);
        if (golden.get("target_methods") instanceof List<?> t && t.isEmpty()) return 0;
        String title = "impact 候选 #" + sessionId;
        boolean e2e = isE2eSession(sessionId);
        repo.insertCandidate(sessionId, node, "RAM_IMPACT", title, toJson(golden), edited, e2e, now);
        return 1;
    }

    private boolean isE2eSession(long sessionId) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (AgentEvent ev : events) {
            if (ev.getType() == EventType.USER_MSG) {
                Map<String, Object> payload = parse(ev.getPayload());
                Object init = payload == null ? null : payload.get("initialInput");
                if (init instanceof Map<?, ?> m) {
                    Object pp = m.get("project_path");
                    if (pp instanceof String s && s.contains("test-projects")) return true;
                    Object hints = m.get("projectHints");
                    if (hints instanceof List<?> list && list.stream().anyMatch(o ->
                            o instanceof String s && s.contains("test-projects"))) return true;
                }
            }
        }
        return false;
    }

    /** 会话所属项目路径（golden 打分时按项目回查图谱）。 */
    public String projectPathOf(long sessionId) {
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (AgentEvent ev : events) {
            if (ev.getType() != EventType.USER_MSG) continue;
            Map<String, Object> payload = parse(ev.getPayload());
            Object init = payload == null ? null : payload.get("initialInput");
            if (init instanceof Map<?, ?> m) {
                Object pp = m.get("project_path");
                if (pp instanceof String s && !s.isBlank()) return s;
                Object hints = m.get("projectHints");
                if (hints instanceof List<?> list && !list.isEmpty()
                        && list.get(0) instanceof String s && !s.isBlank()) return s;
            }
        }
        return null;
    }

    /** 某会话某节点的最新检查点输出。 */
    public Map<String, Object> latestCheckpoint(String sessionIdStr, String nodeName) {        if (sessionIdStr == null || sessionIdStr.isBlank()) return null;
        long sessionId = Long.parseLong(sessionIdStr);
        List<AgentEvent> events = eventRepo.findBySessionId(sessionId);
        for (int i = events.size() - 1; i >= 0; i--) {
            AgentEvent ev = events.get(i);
            if (ev.getType() != EventType.CHECKPOINT) continue;
            Map<String, Object> payload = parse(ev.getPayload());
            if (payload == null || !nodeName.equals(payload.get("nodeName"))) continue;
            if (payload.get("output") instanceof Map<?, ?> out) {
                Map<String, Object> result = new LinkedHashMap<>();
                out.forEach((k, v) -> result.put(String.valueOf(k), v));
                return result;
            }
            return Map.of();
        }
        return null;
    }

    private Map<String, Object> parse(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return null;
        }
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
