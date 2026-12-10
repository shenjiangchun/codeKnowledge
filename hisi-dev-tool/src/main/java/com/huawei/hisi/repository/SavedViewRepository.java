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
 * 保存视图（v7.0 M1.6）：本人可见的筛选组合，filters 为 JSON 字符串。
 */
@Repository
public class SavedViewRepository {

    private final JdbcTemplate jdbc;

    public SavedViewRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record SavedView(Long id, String owner, String name, String filters,
                            Long createdAt, Long updatedAt) {}

    private static final RowMapper<SavedView> ROW_MAPPER = (rs, rowNum) ->
            new SavedView(rs.getLong("id"), rs.getString("owner"), rs.getString("name"),
                    rs.getString("filters"), rs.getLong("created_at"), rs.getLong("updated_at"));

    public SavedView create(String owner, String name, String filters) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO team_saved_view (owner, name, filters) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, owner);
            ps.setString(2, name);
            ps.setString(3, filters);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("SELECT * FROM team_saved_view WHERE id = ?", ROW_MAPPER, id).get(0);
    }

    public List<SavedView> listByOwner(String owner) {
        return jdbc.query("SELECT * FROM team_saved_view WHERE owner = ? ORDER BY id", ROW_MAPPER, owner);
    }

    public Optional<SavedView> findById(Long id) {
        List<SavedView> rows = jdbc.query("SELECT * FROM team_saved_view WHERE id = ?", ROW_MAPPER, id);
        return rows.stream().findFirst();
    }

    public boolean update(Long id, String owner, String name, String filters) {
        int rows = jdbc.update("""
                UPDATE team_saved_view
                SET name = ?, filters = ?, updated_at = strftime('%s','now')
                WHERE id = ? AND owner = ?
                """, name, filters, id, owner);
        return rows > 0;
    }

    public boolean delete(Long id, String owner) {
        int rows = jdbc.update("DELETE FROM team_saved_view WHERE id = ? AND owner = ?", id, owner);
        return rows > 0;
    }
}
