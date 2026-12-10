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
 * agent 配置仓储（v7.0 M2.2，team_agent）。
 * Access：OWNER（仅本人可见可用）/ PROJECT（项目内成员可见）/ TEAM（全团队可见）。
 */
@Repository
public class AgentRepository {

    public static final String ACCESS_OWNER = "OWNER";
    public static final String ACCESS_PROJECT = "PROJECT";
    public static final String ACCESS_TEAM = "TEAM";

    private final JdbcTemplate jdbc;

    public AgentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Agent(Long id, String owner, String name, String instructions, String model,
                        String skills, String access, Long runtimeId, int maxConcurrent,
                        Long createdAt, Long updatedAt) {}

    private static final RowMapper<Agent> ROW_MAPPER = (rs, rowNum) ->
            new Agent(rs.getLong("id"), rs.getString("owner"), rs.getString("name"),
                    rs.getString("instructions"), rs.getString("model"), rs.getString("skills"),
                    rs.getString("access"), rs.getLong("runtime_id") == 0 ? null : rs.getLong("runtime_id"),
                    rs.getInt("max_concurrent"), rs.getLong("created_at"), rs.getLong("updated_at"));

    public Agent create(String owner, String name, String instructions, String model,
                        String skills, String access, Long runtimeId, int maxConcurrent) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_agent (owner, name, instructions, model, skills, access, runtime_id, max_concurrent)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, owner);
            ps.setString(2, name);
            ps.setString(3, instructions);
            ps.setString(4, model);
            ps.setString(5, skills == null ? "[]" : skills);
            ps.setString(6, access);
            if (runtimeId == null) {
                ps.setNull(7, java.sql.Types.INTEGER);
            } else {
                ps.setLong(7, runtimeId);
            }
            ps.setInt(8, maxConcurrent);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Agent> findById(Long id) {
        return jdbc.query("SELECT * FROM team_agent WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public boolean update(Long id, String name, String instructions, String model,
                          String skills, String access, Long runtimeId, int maxConcurrent) {
        int rows = jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    UPDATE team_agent
                    SET name = ?, instructions = ?, model = ?, skills = ?, access = ?,
                        runtime_id = ?, max_concurrent = ?, updated_at = strftime('%s','now')
                    WHERE id = ?
                    """);
            ps.setString(1, name);
            ps.setString(2, instructions);
            ps.setString(3, model);
            ps.setString(4, skills);
            ps.setString(5, access);
            if (runtimeId == null) {
                ps.setNull(6, java.sql.Types.INTEGER);
            } else {
                ps.setLong(6, runtimeId);
            }
            ps.setInt(7, maxConcurrent);
            ps.setLong(8, id);
            return ps;
        });
        return rows > 0;
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_agent WHERE id = ?", id);
        return rows > 0;
    }

    /** 插件绑定（v7.0 M5.5）：team_agent.plugins 列直写（独立列，不扩大 Agent 投影面）。 */
    public void setPlugins(Long id, String pluginsJson) {
        jdbc.update("UPDATE team_agent SET plugins = ?, updated_at = strftime('%s','now') WHERE id = ?",
                pluginsJson, id);
    }

    /** 插件绑定名单读取。 */
    public List<String> pluginNames(Long id) {
        List<String> rows = jdbc.query("SELECT plugins FROM team_agent WHERE id = ?",
                (rs, n) -> rs.getString("plugins"), id);
        String json = rows.stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    public List<Agent> findAll() {
        return jdbc.query("SELECT * FROM team_agent ORDER BY id", ROW_MAPPER);
    }

    /** 本人可见：自己的 + TEAM 全局 + PROJECT 同项目成员（本人 userId 与 owner 有共同项目）。 */
    public List<Agent> listVisibleTo(String ownerUsername, Long userId) {
        return jdbc.query("""
                SELECT a.* FROM team_agent a
                WHERE a.owner = ?
                   OR a.access = 'TEAM'
                   OR (a.access = 'PROJECT' AND a.owner IN (
                       SELECT u.username FROM sys_project_member m1
                       JOIN sys_project_member m2 ON m2.project_id = m1.project_id AND m2.status = 'APPROVED'
                       JOIN sys_user u ON u.id = m2.user_id
                       WHERE m1.user_id = ? AND m1.status = 'APPROVED'
                   ))
                ORDER BY a.id
                """, ROW_MAPPER, ownerUsername, userId);
    }
}
