package com.huawei.hisi.eval;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 评测台的 JdbcTemplate 仓储（照 {@code WorkbenchFixRunRepository} 的 KeyHolder 写法）。
 * 返回 Map 行便于直接序列化给 REST。
 */
@Repository
public class EvalRepository {

    private static final Logger log = LoggerFactory.getLogger(EvalRepository.class);

    private final JdbcTemplate jdbcTemplate;

    public EvalRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== eval_case ====================

    public long insertCase(String caseKey, String suite, String kind, String title, String projectPath,
                           String goldenJson, Long sourceSessionId, long createdAt) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO eval_case (case_key, suite, kind, title, project_path, golden_json,"
                            + " source_session_id, golden_version, status, enabled, created_at)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'ACTIVE', 1, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, caseKey);
            ps.setString(2, suite);
            ps.setString(3, kind);
            ps.setString(4, title);
            ps.setString(5, projectPath);
            ps.setString(6, goldenJson);
            if (sourceSessionId == null) ps.setNull(7, java.sql.Types.INTEGER);
            else ps.setLong(7, sourceSessionId);
            ps.setLong(8, createdAt);
            return ps;
        }, key);
        Number id = key.getKey();
        return id == null ? -1 : id.longValue();
    }

    public List<Map<String, Object>> listCases(String suite) {
        return jdbcTemplate.query(
                "SELECT id, case_key, suite, kind, title, project_path, golden_json, source_session_id,"
                        + " golden_version, status, enabled, created_at FROM eval_case"
                        + " WHERE enabled = 1 AND status = 'ACTIVE' AND (? = '' OR suite = ?) ORDER BY id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("case_key", rs.getString("case_key"));
                    m.put("suite", rs.getString("suite"));
                    m.put("kind", rs.getString("kind"));
                    m.put("title", rs.getString("title"));
                    m.put("project_path", rs.getString("project_path"));
                    m.put("golden_json", rs.getString("golden_json"));
                    m.put("source_session_id", nullableLong(rs.getObject("source_session_id")));
                    m.put("golden_version", rs.getInt("golden_version"));
                    m.put("status", rs.getString("status"));
                    m.put("enabled", rs.getInt("enabled"));
                    m.put("created_at", rs.getLong("created_at"));
                    return m;
                }, suite, suite);
    }

    public void markCaseStatus(long id, String status) {
        jdbcTemplate.update("UPDATE eval_case SET status = ? WHERE id = ?", status, id);
    }

    // ==================== eval_run ====================

    public long insertRun(String suite, String mode, long startedAt, String modelsJson) {
        KeyHolder key = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO eval_run (suite, mode, started_at, status, models_json) VALUES (?, ?, ?, 'RUNNING', ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, suite);
            ps.setString(2, mode);
            ps.setLong(3, startedAt);
            ps.setString(4, modelsJson);
            return ps;
        }, key);
        Number id = key.getKey();
        return id == null ? -1 : id.longValue();
    }

    public void finishRun(long runId, long finishedAt, String status) {
        jdbcTemplate.update("UPDATE eval_run SET finished_at = ?, status = ? WHERE id = ?",
                finishedAt, status, runId);
    }

    public List<Map<String, Object>> listRuns(int limit) {
        return jdbcTemplate.query(
                "SELECT id, suite, mode, started_at, finished_at, status, models_json FROM eval_run"
                        + " ORDER BY id DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("suite", rs.getString("suite"));
                    m.put("mode", rs.getString("mode"));
                    m.put("startedAt", rs.getLong("started_at"));
                    m.put("finishedAt", nullableLong(rs.getObject("finished_at")));
                    m.put("status", rs.getString("status"));
                    m.put("modelsJson", rs.getString("models_json"));
                    return m;
                }, limit);
    }

    // ==================== eval_case_result ====================

    public void insertResult(long runId, long caseId, String scoreJson, Boolean passed,
                             String status, long createdAt) {
        jdbcTemplate.update(
                "INSERT OR REPLACE INTO eval_case_result (run_id, case_id, score_json, passed, status, created_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?)",
                runId, caseId, scoreJson, passed == null ? null : (passed ? 1 : 0), status, createdAt);
    }

    public List<Map<String, Object>> listResults(long runId) {
        return jdbcTemplate.query(
                "SELECT case_id, score_json, passed, status FROM eval_case_result WHERE run_id = ? ORDER BY case_id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("caseId", rs.getLong("case_id"));
                    m.put("scoreJson", rs.getString("score_json"));
                    m.put("passed", rs.getObject("passed"));
                    m.put("status", rs.getString("status"));
                    return m;
                }, runId);
    }

    // ==================== eval_candidate ====================

    public void insertCandidate(long sessionId, String nodeName, String kind, String title,
                                String goldenJson, boolean edited, boolean e2e, long createdAt) {
        jdbcTemplate.update(
                "INSERT OR REPLACE INTO eval_candidate (session_id, node_name, kind, title, golden_json,"
                        + " is_edited, is_e2e, status, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'NEW', ?)",
                sessionId, nodeName, kind, title, goldenJson, edited ? 1 : 0, e2e ? 1 : 0, createdAt);
    }

    public List<Map<String, Object>> listCandidates(String status) {
        return jdbcTemplate.query(
                "SELECT id, session_id, node_name, kind, title, golden_json, is_edited, is_e2e, status, created_at"
                        + " FROM eval_candidate WHERE (? = '' OR status = ?) ORDER BY id DESC",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("sessionId", rs.getLong("session_id"));
                    m.put("nodeName", rs.getString("node_name"));
                    m.put("kind", rs.getString("kind"));
                    m.put("title", rs.getString("title"));
                    m.put("goldenJson", rs.getString("golden_json"));
                    m.put("edited", rs.getInt("is_edited") == 1);
                    m.put("e2e", rs.getInt("is_e2e") == 1);
                    m.put("status", rs.getString("status"));
                    m.put("createdAt", rs.getLong("created_at"));
                    return m;
                }, status, status);
    }

    public void updateCandidateStatus(long id, String status) {
        jdbcTemplate.update("UPDATE eval_candidate SET status = ? WHERE id = ?", status, id);
    }

    private static Long nullableLong(Object o) {
        if (o == null) return null;
        return o instanceof Number n ? n.longValue() : Long.valueOf(o.toString());
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
