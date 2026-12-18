package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;

/**
 * 唤醒规则仓储（v7.0 M2.5，team_wakeup）。上限 32 条/issue；done 后全部关闭。
 */
@Repository
public class WakeupRepository {

    private final JdbcTemplate jdbc;

    public WakeupRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Wakeup(Long id, Long issueId, String kind, String condition, String instruction,
                         Long agentId, boolean active, Long lastFiredAt, Long createdAt) {}

    private static final RowMapper<Wakeup> ROW_MAPPER = (rs, n) ->
            new Wakeup(rs.getLong("id"), rs.getLong("issue_id"), rs.getString("kind"),
                    rs.getString("condition"), rs.getString("instruction"),
                    rs.getLong("agent_id") == 0 ? null : rs.getLong("agent_id"),
                    rs.getInt("active") != 0,
                    rs.getLong("last_fired_at") == 0 ? null : rs.getLong("last_fired_at"),
                    rs.getLong("created_at"));

    public Wakeup create(Long issueId, String kind, String condition, String instruction, Long agentId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_wakeup (issue_id, kind, condition, instruction, agent_id)
                    VALUES (?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, issueId);
            ps.setString(2, kind);
            ps.setString(3, condition == null ? "{}" : condition);
            ps.setString(4, instruction);
            if (agentId == null) {
                ps.setNull(5, java.sql.Types.INTEGER);
            } else {
                ps.setLong(5, agentId);
            }
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("SELECT * FROM team_wakeup WHERE id = ?", ROW_MAPPER, id).get(0);
    }

    public int countActiveByIssue(Long issueId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_wakeup WHERE issue_id = ? AND active = 1", Integer.class, issueId);
        return count == null ? 0 : count;
    }

    public List<Wakeup> listByIssue(Long issueId) {
        return jdbc.query("SELECT * FROM team_wakeup WHERE issue_id = ? ORDER BY id", ROW_MAPPER, issueId);
    }

    public List<Wakeup> listActiveByKind(Long issueId, String kind) {
        return jdbc.query("SELECT * FROM team_wakeup WHERE issue_id = ? AND kind = ? AND active = 1",
                ROW_MAPPER, issueId, kind);
    }

    /** 全部激活的规则（周期扫描 + 跨 issue 事件）。 */
    public List<Wakeup> listActive() {
        return jdbc.query("SELECT * FROM team_wakeup WHERE active = 1 ORDER BY id", ROW_MAPPER);
    }

    public void markFired(Long id) {
        jdbc.update("UPDATE team_wakeup SET last_fired_at = strftime('%s','now') WHERE id = ?", id);
    }

    public void deactivate(Long id) {
        jdbc.update("UPDATE team_wakeup SET active = 0 WHERE id = ?", id);
    }

    public void deactivateByIssue(Long issueId) {
        jdbc.update("UPDATE team_wakeup SET active = 0 WHERE issue_id = ? AND active = 1", issueId);
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_wakeup WHERE id = ?", id);
        return rows > 0;
    }

    /** P2（2026-12-18）：编辑唤醒规则——之前只能删了重建。 */
    public boolean update(Long id, String kind, String condition, String instruction, Long agentId) {
        int rows = jdbc.update("""
                UPDATE team_wakeup SET kind = ?, condition = ?, instruction = ?, agent_id = ?
                WHERE id = ?
                """, kind, condition, instruction, agentId, id);
        return rows > 0;
    }

    /** 项目级的唤醒规则（F9「定时自动化」页聚合展示用）：规则 + 所属 issue 的序号与标题。 */
    public record WakeupInProject(Wakeup wakeup, String issueIdentifier, String issueTitle) {}

    public List<WakeupInProject> listByProject(String projectId) {
        return jdbc.query("""
                SELECT w.*, i.identifier AS issue_identifier, i.title AS issue_title
                FROM team_wakeup w JOIN team_issue i ON i.id = w.issue_id
                WHERE i.project_id = ?
                ORDER BY w.active DESC, w.id
                """, (rs, n) -> new WakeupInProject(
                ROW_MAPPER.mapRow(rs, n),
                rs.getString("issue_identifier"),
                rs.getString("issue_title")),
                projectId);
    }
}
