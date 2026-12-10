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
 * 统一会话仓储（v7.0 M4.2，team_session）。kind = platform（平台会话）/ cli（运行时 CLI 会话）。
 * 归属 owner，仅本人可见/可读。
 */
@Repository
public class SessionRepository {

    private final JdbcTemplate jdbc;

    public SessionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Session(Long id, String owner, String kind, String title, Long taskId, Long createdAt) {}

    private static final RowMapper<Session> ROW_MAPPER = (rs, n) ->
            new Session(rs.getLong("id"), rs.getString("owner"), rs.getString("kind"),
                    rs.getString("title"), rs.getLong("task_id") == 0 ? null : rs.getLong("task_id"),
                    rs.getLong("created_at"));

    public Session create(String owner, String kind, String title, Long taskId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_session (owner, kind, title, task_id)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, owner);
            ps.setString(2, kind);
            ps.setString(3, title);
            if (taskId == null) {
                ps.setNull(4, java.sql.Types.INTEGER);
            } else {
                ps.setLong(4, taskId);
            }
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Session> findById(Long id) {
        return jdbc.query("SELECT * FROM team_session WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public List<Session> listByOwner(String owner) {
        return jdbc.query("SELECT * FROM team_session WHERE owner = ? ORDER BY id DESC", ROW_MAPPER, owner);
    }
}
