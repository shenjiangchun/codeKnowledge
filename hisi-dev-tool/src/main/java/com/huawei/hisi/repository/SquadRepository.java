package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * 小队仓储（v7.0 M5.3，team_squad / team_squad_member）。
 * 项目内组织单元：负责人 + 成员；issue 归属 team_issue.squad_id；解散回落（issue 清空归属）。
 */
@Repository
public class SquadRepository {

    private final JdbcTemplate jdbc;

    public SquadRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Squad(Long id, String projectId, String name, Long leadId, Long createdAt) {}

    private static final RowMapper<Squad> ROW_MAPPER = (rs, n) ->
            new Squad(rs.getLong("id"), rs.getString("project_id"), rs.getString("name"),
                    rs.getLong("lead_id") == 0 ? null : rs.getLong("lead_id"), rs.getLong("created_at"));

    public Squad create(String projectId, String name, Long leadId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_squad (project_id, name, lead_id) VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectId);
            ps.setString(2, name);
            if (leadId == null) {
                ps.setNull(3, java.sql.Types.INTEGER);
            } else {
                ps.setLong(3, leadId);
            }
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Squad> findById(Long id) {
        return jdbc.query("SELECT * FROM team_squad WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public List<Squad> listByProject(String projectId) {
        return jdbc.query("SELECT * FROM team_squad WHERE project_id = ? ORDER BY id", ROW_MAPPER, projectId);
    }

    public boolean update(Long id, String name, Long leadId) {
        int rows = jdbc.update("""
                UPDATE team_squad SET name = COALESCE(?, name), lead_id = COALESCE(?, lead_id) WHERE id = ?
                """, name, leadId, id);
        return rows > 0;
    }

    /** 解散：删成员 + 删小队 + issue 归属回落（squad_id 置空）。 */
    public boolean dissolve(Long id) {
        Optional<Squad> squad = findById(id);
        if (squad.isEmpty()) {
            return false;
        }
        jdbc.update("DELETE FROM team_squad_member WHERE squad_id = ?", id);
        jdbc.update("UPDATE team_issue SET squad_id = NULL WHERE squad_id = ?", id);
        int rows = jdbc.update("DELETE FROM team_squad WHERE id = ?", id);
        return rows > 0;
    }

    // ──────────── 成员 ────────────

    public void addMember(Long squadId, Long userId) {
        jdbc.update("""
                INSERT OR IGNORE INTO team_squad_member (squad_id, user_id) VALUES (?, ?)
                """, squadId, userId);
    }

    public void removeMember(Long squadId, Long userId) {
        jdbc.update("DELETE FROM team_squad_member WHERE squad_id = ? AND user_id = ?", squadId, userId);
    }

    public List<Long> listMemberIds(Long squadId) {
        return jdbc.query("SELECT user_id FROM team_squad_member WHERE squad_id = ? ORDER BY id",
                (rs, n) -> rs.getLong("user_id"), squadId);
    }

    // ──────────── issue 归属 ────────────

    public void assignIssue(Long issueId, Long squadId) {
        jdbc.update("UPDATE team_issue SET squad_id = ? WHERE id = ?", squadId, issueId);
    }

    public Long squadIdOfIssue(Long issueId) {
        List<Long> rows = jdbc.query("SELECT squad_id FROM team_issue WHERE id = ?",
                (rs, n) -> rs.getLong("squad_id") == 0 ? null : rs.getLong("squad_id"), issueId);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
