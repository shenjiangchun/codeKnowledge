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
 * 插件仓储（v7.0 M5.5，team_plugin）。上传=内容更新版本+1；启用禁用独立；agent 绑定加载见 team_agent.plugins。
 */
@Repository
public class PluginRepository {

    private final JdbcTemplate jdbc;

    public PluginRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Plugin(Long id, String name, int version, String content, boolean enabled,
                         String createdBy, Long createdAt, Long updatedAt) {}

    private static final RowMapper<Plugin> ROW_MAPPER = (rs, n) ->
            new Plugin(rs.getLong("id"), rs.getString("name"), rs.getInt("version"),
                    rs.getString("content"), rs.getInt("enabled") != 0, rs.getString("created_by"),
                    rs.getLong("created_at"), rs.getLong("updated_at"));

    /** 上传/安装：同名存在则内容更新 + 版本 +1。 */
    public Plugin install(String name, String content, String createdBy) {
        Optional<Plugin> existing = findByName(name);
        if (existing.isPresent()) {
            jdbc.update("""
                    UPDATE team_plugin SET content = ?, version = version + 1, updated_at = strftime('%s','now')
                    WHERE id = ?
                    """, content, existing.get().id());
            return findById(existing.get().id()).orElseThrow();
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_plugin (name, content, created_by) VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, content);
            ps.setString(3, createdBy);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Plugin> findById(Long id) {
        return jdbc.query("SELECT * FROM team_plugin WHERE id = ?", ROW_MAPPER, id).stream().findFirst();
    }

    public Optional<Plugin> findByName(String name) {
        return jdbc.query("SELECT * FROM team_plugin WHERE name = ?", ROW_MAPPER, name).stream().findFirst();
    }

    public List<Plugin> findAll() {
        return jdbc.query("SELECT * FROM team_plugin ORDER BY name", ROW_MAPPER);
    }

    public boolean setEnabled(Long id, boolean enabled) {
        int rows = jdbc.update("UPDATE team_plugin SET enabled = ?, updated_at = strftime('%s','now') WHERE id = ?",
                enabled ? 1 : 0, id);
        return rows > 0;
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_plugin WHERE id = ?", id);
        return rows > 0;
    }
}
