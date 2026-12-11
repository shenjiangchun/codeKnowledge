package com.huawei.hisi.repository;

import com.huawei.hisi.model.User;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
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
                    rs.getString("role"), rs.getString("status"), rs.getLong("created_at"));

    private static final RowMapper<UserWithPassword> USER_WITH_PW_MAPPER = (rs, rowNum) ->
            new UserWithPassword(rs.getLong("id"), rs.getString("username"),
                    rs.getString("password"), rs.getString("role"),
                    rs.getString("status"), rs.getLong("created_at"));

    public record UserWithPassword(Long id, String username, String password, String role,
                                   String status, Long createdAt) {}

    /** 待激活邀请行（按令牌哈希命中、未过期、INVITED 状态）。 */
    public record InviteRow(Long id, String username, String role, String projectId) {}

    public Optional<UserWithPassword> findByUsername(String username) {
        List<UserWithPassword> results = jdbc.query(
                "SELECT id, username, password, role, status, created_at FROM sys_user WHERE username = ?",
                USER_WITH_PW_MAPPER, username);
        return results.stream().findFirst();
    }

    public User save(String username, String encodedPassword, String role) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO sys_user (username, password, role, status) VALUES (?, ?, ?, 'ACTIVE')",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, username);
            ps.setString(2, encodedPassword);
            ps.setString(3, role);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return new User(id, username, role, "ACTIVE", null);
    }

    /** 创建待激活账号：仅凭邀请令牌可激活（v7.0 M1 邀请制）。 */
    public User saveInvited(String username, String role, String tokenHash, long expiresAt, String projectId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                            INSERT INTO sys_user (username, password, role, status, invite_token, invite_expires_at, invite_project_id)
                            VALUES (?, '', ?, 'INVITED', ?, ?, ?)
                            """,
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, username);
            ps.setString(2, role);
            ps.setString(3, tokenHash);
            ps.setLong(4, expiresAt);
            ps.setString(5, projectId);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return new User(id, username, role, "INVITED", null);
    }

    /** 按令牌哈希命中待激活账号（未过期、INVITED）。 */
    public Optional<InviteRow> findInvitedByTokenHash(String tokenHash, long nowSeconds) {
        List<InviteRow> rows = jdbc.query("""
                        SELECT id, username, role, invite_project_id FROM sys_user
                        WHERE invite_token = ? AND status = 'INVITED'
                          AND (invite_expires_at IS NULL OR invite_expires_at > ?)
                        """,
                (rs, rowNum) -> new InviteRow(rs.getLong("id"), rs.getString("username"),
                        rs.getString("role"), rs.getString("invite_project_id")),
                tokenHash, nowSeconds);
        return rows.stream().findFirst();
    }

    /** 激活：设置密码并清空邀请令牌。仅 INVITED 状态生效，返回受影响行数。 */
    public boolean activate(Long id, String encodedPassword) {
        int rows = jdbc.update("""
                        UPDATE sys_user
                        SET password = ?, status = 'ACTIVE', invite_token = NULL,
                            invite_expires_at = NULL, updated_at = strftime('%s','now')
                        WHERE id = ? AND status = 'INVITED'
                        """,
                encodedPassword, id);
        return rows > 0;
    }

    public List<User> findAll() {
        return jdbc.query("SELECT id, username, role, status, created_at FROM sys_user ORDER BY id", USER_ROW_MAPPER);
    }

    public boolean updateRole(Long id, String role) {
        int rows = jdbc.update("UPDATE sys_user SET role = ?, updated_at = strftime('%s','now') WHERE id = ?",
                role, id);
        return rows > 0;
    }

    public boolean setStatus(Long id, String status) {
        int rows = jdbc.update("UPDATE sys_user SET status = ?, updated_at = strftime('%s','now') WHERE id = ?",
                status, id);
        return rows > 0;
    }

    public boolean updatePassword(Long id, String encodedPassword) {
        int rows = jdbc.update("UPDATE sys_user SET password = ?, updated_at = strftime('%s','now') WHERE id = ?",
                encodedPassword, id);
        return rows > 0;
    }

    public Optional<String> findStatusByUsername(String username) {
        List<String> rows = jdbc.query("SELECT status FROM sys_user WHERE username = ?",
                (rs, rowNum) -> rs.getString("status"), username);
        return rows.stream().findFirst();
    }

    public boolean existsByUsername(String username) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE username = ?",
                Integer.class, username);
        return count != null && count > 0;
    }

    /**
     * 团队通讯录模糊搜索（v7.0 体验补全：成员/负责人选择器）。只返回可协作账号
     * （ACTIVE / 待激活 INVITED），不含口令等敏感列；q 为空按用户名取前 limit 条，
     * 非空按「用户名子串 或 精确 id」匹配，完全同名优先。
     */
    public List<User> searchDirectory(String query, int limit) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return jdbc.query("""
                    SELECT id, username, role, status, created_at FROM sys_user
                    WHERE status IN ('ACTIVE', 'INVITED')
                    ORDER BY CASE status WHEN 'ACTIVE' THEN 0 ELSE 1 END, username
                    LIMIT ?
                    """, USER_ROW_MAPPER, limit);
        }
        String lower = q.toLowerCase();
        Long id = q.matches("\\d{1,18}") ? Long.parseLong(q) : null;
        StringBuilder sql = new StringBuilder("""
                SELECT id, username, role, status, created_at FROM sys_user
                WHERE status IN ('ACTIVE', 'INVITED')
                  AND (LOWER(username) LIKE ? ESCAPE '\\'
                """);
        List<Object> args = new ArrayList<>();
        args.add("%" + escapeLike(lower) + "%");
        if (id != null) {
            sql.append(" OR id = ?");
            args.add(id);
        }
        sql.append(") ORDER BY (LOWER(username) = ?) DESC, LENGTH(username), username LIMIT ?");
        args.add(lower);
        args.add(limit);
        return jdbc.query(sql.toString(), USER_ROW_MAPPER, args.toArray());
    }

    /** 批量取用户名（小队成员等列表回填姓名，避免逐个查）。 */
    public List<User> findUsernamesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<User> out = new ArrayList<>();
        List<Long> all = new ArrayList<>(new java.util.TreeSet<>(ids));
        // SQLite 变量个数有上限，分批 IN
        for (int from = 0; from < all.size(); from += 500) {
            List<Long> chunk = all.subList(from, Math.min(from + 500, all.size()));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            out.addAll(jdbc.query("SELECT id, username, role, status, created_at FROM sys_user WHERE id IN (" + marks + ")",
                    USER_ROW_MAPPER, chunk.toArray()));
        }
        return out;
    }

    /** LIKE 通配符转义（配合 ESCAPE '\'），用户输入的 % _ 不当通配用。 */
    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public boolean existsById(Long id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE id = ?",
                Integer.class, id);
        return count != null && count > 0;
    }
}
