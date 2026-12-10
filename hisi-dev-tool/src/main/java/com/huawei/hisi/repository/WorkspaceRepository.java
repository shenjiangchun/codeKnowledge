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
 * 多工作区仓储（v7.0 M5.8，team_workspace + sys_project.workspace_id）。
 * 隔离语义沿用项目可见性/成员门（跨工作区项目本就不可见），工作区提供分组维度。
 */
@Repository
public class WorkspaceRepository {

    private final JdbcTemplate jdbc;

    public WorkspaceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Workspace(Long id, String name, Long createdAt) {}

    private static final RowMapper<Workspace> ROW_MAPPER = (rs, n) ->
            new Workspace(rs.getLong("id"), rs.getString("name"), rs.getLong("created_at"));

    public Workspace create(String name) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO team_workspace (name) VALUES (?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Workspace> findById(Long id) {
        return jdbc.query("SELECT * FROM team_workspace WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public List<Workspace> findAll() {
        return jdbc.query("SELECT * FROM team_workspace ORDER BY id", ROW_MAPPER);
    }

    public boolean rename(Long id, String name) {
        int rows = jdbc.update("UPDATE team_workspace SET name = ? WHERE id = ?", name, id);
        return rows > 0;
    }

    /** 删除工作区：项目归属回落（workspace_id 置空），项目本体不动。 */
    public boolean delete(Long id) {
        if (findById(id).isEmpty()) {
            return false;
        }
        jdbc.update("UPDATE sys_project SET workspace_id = NULL WHERE workspace_id = ?", id);
        int rows = jdbc.update("DELETE FROM team_workspace WHERE id = ?", id);
        return rows > 0;
    }

    /** 项目绑定到工作区。 */
    public void bindProject(Long workspaceId, String projectId) {
        jdbc.update("UPDATE sys_project SET workspace_id = ? WHERE id = ?", workspaceId, projectId);
    }

    /** 工作区下项目 id 列表（顺序无关断言用）。 */
    public List<String> projectIds(Long workspaceId) {
        return jdbc.query("SELECT id FROM sys_project WHERE workspace_id = ? ORDER BY id",
                (rs, n) -> rs.getString("id"), workspaceId);
    }
}
