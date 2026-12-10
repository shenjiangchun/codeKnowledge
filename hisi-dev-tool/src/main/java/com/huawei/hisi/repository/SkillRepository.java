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
 * 团队技能库仓储（v7.0 M4.1，team_skill）。agent 经 team_agent.skills JSON 绑定技能名。
 * 版本号随内容更新 +1；绑定 agent 的技能名存在性在控制器校验。
 */
@Repository
public class SkillRepository {

    private final JdbcTemplate jdbc;

    public SkillRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Skill(Long id, String name, String description, String content,
                        int version, String createdBy, Long createdAt, Long updatedAt) {}

    private static final RowMapper<Skill> ROW_MAPPER = (rs, n) ->
            new Skill(rs.getLong("id"), rs.getString("name"), rs.getString("description"),
                    rs.getString("content"), rs.getInt("version"), rs.getString("created_by"),
                    rs.getLong("created_at"), rs.getLong("updated_at"));

    public Skill create(String name, String description, String content, String createdBy) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_skill (name, description, content, created_by)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, description);
            ps.setString(3, content);
            ps.setString(4, createdBy);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Skill> findById(Long id) {
        return jdbc.query("SELECT * FROM team_skill WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public Optional<Skill> findByName(String name) {
        return jdbc.query("SELECT * FROM team_skill WHERE name = ?", ROW_MAPPER, name).stream().findFirst();
    }

    public List<Skill> findAll() {
        return jdbc.query("SELECT * FROM team_skill ORDER BY name", ROW_MAPPER);
    }

    /** 内容更新 → 版本 +1。 */
    public boolean update(Long id, String description, String content) {
        int rows = jdbc.update("""
                UPDATE team_skill
                SET description = COALESCE(?, description), content = COALESCE(?, content),
                    version = version + 1, updated_at = strftime('%s','now')
                WHERE id = ?
                """, description, content, id);
        return rows > 0;
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_skill WHERE id = ?", id);
        return rows > 0;
    }
}
