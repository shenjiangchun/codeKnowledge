package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * HiSi 运行时 SDD 链现场仓储（v7.0 M2.9，team_runtime_chain）。
 * 每 issue 一条：stage 机位 + state_json（方案/反馈/追问/开发轮次），人工门恢复依据。
 */
@Repository
public class ChainStateRepository {

    private final JdbcTemplate jdbc;

    public ChainStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record ChainState(Long id, Long issueId, Long agentId, String stage, String stateJson,
                             Long gatePostedAt, Long lastRemindedAt, Long updatedAt) {}

    private static final RowMapper<ChainState> ROW_MAPPER = (rs, n) ->
            new ChainState(rs.getLong("id"), rs.getLong("issue_id"),
                    rs.getLong("agent_id") == 0 ? null : rs.getLong("agent_id"),
                    rs.getString("stage"), rs.getString("state_json"),
                    rs.getLong("gate_posted_at") == 0 ? null : rs.getLong("gate_posted_at"),
                    rs.getLong("last_reminded_at") == 0 ? null : rs.getLong("last_reminded_at"),
                    rs.getLong("updated_at"));

    public void upsert(Long issueId, Long agentId, String stage, String stateJson) {
        int rows = jdbc.update("""
                UPDATE team_runtime_chain
                SET agent_id = ?, stage = ?, state_json = ?, updated_at = strftime('%s','now')
                WHERE issue_id = ?
                """, agentId, stage, stateJson, issueId);
        if (rows == 0) {
            jdbc.update("""
                    INSERT INTO team_runtime_chain (issue_id, agent_id, stage, state_json)
                    VALUES (?, ?, ?, ?)
                    """, issueId, agentId, stage, stateJson);
        }
    }

    public Optional<ChainState> findByIssue(Long issueId) {
        return jdbc.query("SELECT * FROM team_runtime_chain WHERE issue_id = ?", ROW_MAPPER, issueId)
                .stream().findFirst();
    }

    public List<ChainState> listWaitingGate() {
        return jdbc.query("SELECT * FROM team_runtime_chain WHERE stage = 'GATE' ORDER BY gate_posted_at",
                ROW_MAPPER);
    }

    public List<ChainState> listAll() {
        return jdbc.query("SELECT * FROM team_runtime_chain ORDER BY issue_id", ROW_MAPPER);
    }

    public void markGatePosted(Long issueId) {
        jdbc.update("""
                UPDATE team_runtime_chain SET gate_posted_at = strftime('%s','now'),
                    updated_at = strftime('%s','now') WHERE issue_id = ?
                """, issueId);
    }

    public void markReminded(Long issueId) {
        jdbc.update("""
                UPDATE team_runtime_chain SET last_reminded_at = strftime('%s','now'),
                    updated_at = strftime('%s','now') WHERE issue_id = ?
                """, issueId);
    }

    public void delete(Long issueId) {
        jdbc.update("DELETE FROM team_runtime_chain WHERE issue_id = ?", issueId);
    }
}
