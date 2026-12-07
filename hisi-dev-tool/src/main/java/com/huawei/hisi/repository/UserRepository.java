package com.huawei.hisi.repository;

import com.huawei.hisi.model.User;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<User> USER_ROW_MAPPER = (rs, rowNum) ->
            new User(rs.getLong("id"), rs.getString("username"),
                    rs.getString("role"), rs.getLong("created_at"));

    private static final RowMapper<UserWithPassword> USER_WITH_PW_MAPPER = (rs, rowNum) ->
            new UserWithPassword(rs.getLong("id"), rs.getString("username"),
                    rs.getString("password"), rs.getString("role"), rs.getLong("created_at"));

    public record UserWithPassword(Long id, String username, String password, String role, Long createdAt) {}

    public Optional<UserWithPassword> findByUsername(String username) {
        List<UserWithPassword> results = jdbc.query(
                "SELECT id, username, password, role, created_at FROM sys_user WHERE username = ?",
                USER_WITH_PW_MAPPER, username);
        return results.stream().findFirst();
    }

    public User save(String username, String encodedPassword, String role) {
        jdbc.update("INSERT INTO sys_user (username, password, role) VALUES (?, ?, ?)",
                username, encodedPassword, role);
        Long id = jdbc.queryForObject("SELECT last_insert_rowid()", Long.class);
        return new User(id, username, role, null);
    }

    public List<User> findAll() {
        return jdbc.query("SELECT id, username, role, created_at FROM sys_user ORDER BY id", USER_ROW_MAPPER);
    }

    public boolean updateRole(Long id, String role) {
        int rows = jdbc.update("UPDATE sys_user SET role = ?, updated_at = strftime('%s','now') WHERE id = ?",
                role, id);
        return rows > 0;
    }

    public boolean existsByUsername(String username) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?",
                Integer.class, username);
        return count != null && count > 0;
    }

    public boolean existsById(Long id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE id = ?",
                Integer.class, id);
        return count != null && count > 0;
    }

    // ──────────────────────── v6.0 multica 账号绑定 ────────────────────────

    public java.util.Optional<String> getMulticaUserId(Long id) {
        List<String> rows = jdbc.query(
                "SELECT multica_user_id FROM sys_user WHERE id = ?", (rs, i) -> rs.getString(1), id);
        return rows.stream().filter(s -> s != null && !s.isBlank()).findFirst();
    }

    public void updateMulticaBinding(Long id, String multicaUserId, String patHash) {
        jdbc.update("UPDATE sys_user SET multica_user_id = ?, multica_pat_hash = ?, updated_at = strftime('%s','now') WHERE id = ?",
                multicaUserId, patHash, id);
    }

    public void clearMulticaBinding(Long id) {
        jdbc.update("UPDATE sys_user SET multica_user_id = NULL, multica_pat_hash = NULL, updated_at = strftime('%s','now') WHERE id = ?",
                id);
    }

    /** 该 multica 账号是否已绑定其它 HiSi 账号（excludeId 排除本人，换绑场景）。 */
    public boolean existsByMulticaUserId(String multicaUserId, Long excludeId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_user WHERE multica_user_id = ? AND id != ?",
                Integer.class, multicaUserId, excludeId);
        return count != null && count > 0;
    }
}
