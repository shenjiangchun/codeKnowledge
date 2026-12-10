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
 * 项目协作文档仓储（v7.0 M5.4，team_doc）。revision 防覆盖：编辑携带旧 revision 返回 false（409）。
 */
@Repository
public class DocRepository {

    private final JdbcTemplate jdbc;

    public DocRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Doc(Long id, String projectId, String title, String content, String author,
                      int revision, Long createdAt, Long updatedAt) {}

    private static final RowMapper<Doc> ROW_MAPPER = (rs, n) ->
            new Doc(rs.getLong("id"), rs.getString("project_id"), rs.getString("title"),
                    rs.getString("content"), rs.getString("author"), rs.getInt("revision"),
                    rs.getLong("created_at"), rs.getLong("updated_at"));

    public Doc create(String projectId, String title, String content, String author) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_doc (project_id, title, content, author)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectId);
            ps.setString(2, title);
            ps.setString(3, content);
            ps.setString(4, author);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Doc> findById(Long id) {
        return jdbc.query("SELECT * FROM team_doc WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public List<Doc> listByProject(String projectId) {
        return jdbc.query("SELECT * FROM team_doc WHERE project_id = ? ORDER BY id", ROW_MAPPER, projectId);
    }

    /** revision 防覆盖：revision 不符返回 false。 */
    public boolean update(Long id, int expectedRevision, String title, String content) {
        int rows = jdbc.update("""
                UPDATE team_doc
                SET title = ?, content = ?, revision = revision + 1, updated_at = strftime('%s','now')
                WHERE id = ? AND revision = ?
                """, title, content, id, expectedRevision);
        return rows > 0;
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_doc WHERE id = ?", id);
        return rows > 0;
    }
}
