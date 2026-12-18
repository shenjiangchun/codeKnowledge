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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Repository
public class UserRepository {

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<User> USER_ROW_MAPPER = (rs, rowNum) ->
            new User(rs.getLong("id"), rs.getString("username"),
                    rs.getString("role"), rs.getString("status"), rs.getLong("created_at"),
                    rs.getString("display_name"));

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
        return new User(id, username, role, "ACTIVE", null, null);
    }

    /** 建号并登记姓名（2026-12-15）。 */
    public User save(String username, String encodedPassword, String role, String displayName) {
        User user = save(username, encodedPassword, role);
        setDisplayName(user.id(), displayName);
        return findById(user.id()).orElse(user);
    }

    /** 登记姓名；清空传 null。表里还没有这一列（老库没完成补列）时返回 false。 */
    public boolean setDisplayName(Long id, String displayName) {
        if (!displayNameColumn()) {
            return false;
        }
        return jdbc.update("UPDATE sys_user SET display_name = ?, updated_at = strftime('%s','now') WHERE id = ?",
                displayName == null || displayName.isBlank() ? null : displayName.trim(), id) > 0;
    }

    private volatile Boolean hasDisplayName;

    /** sys_user 有没有 display_name 列（启动时的初始化器会给老库补列）。查到了才记住；没查到下次再查，免得比初始化器先跑到。 */
    private boolean displayNameColumn() {
        Boolean known = hasDisplayName;
        if (known != null) {
            return known;
        }
        List<String> columns = jdbc.query("PRAGMA table_info(sys_user)", (rs, rowNum) -> rs.getString("name"));
        boolean present = columns.contains("display_name");
        if (present) {
            hasDisplayName = true;
        }
        return present;
    }

    /** SELECT 里取姓名的那一列：有列取列，没列给 NULL（单测里的精简表、还没补列的库都不报错）。 */
    private String displayNameSelect() {
        return displayNameColumn() ? "display_name" : "NULL AS display_name";
    }

    /** WHERE / ORDER BY 里引用姓名列的表达式：同上，没列时用不参与匹配的 NULL。 */
    private String displayNameColumnExpr() {
        return displayNameColumn() ? "display_name" : "NULL";
    }

    /**
     * 批量把用户名换成显示名（2026-12-15：列表、评论作者、时间线不再只显示一串账号名）。
     * 只返回填了姓名的——没查到的由调用方退回用户名；表里还没有姓名列时返回空表。
     */
    public Map<String, String> displayNamesByUsernames(Collection<String> usernames) {
        Map<String, String> out = new LinkedHashMap<>();
        if (usernames == null || usernames.isEmpty() || !displayNameColumn()) {
            return out;
        }
        List<String> keys = usernames.stream().filter(Objects::nonNull).distinct().sorted().toList();
        for (int from = 0; from < keys.size(); from += 500) {
            List<String> chunk = keys.subList(from, Math.min(from + 500, keys.size()));
            String marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            for (User u : jdbc.query("SELECT id, username, role, status, created_at, " + displayNameSelect()
                    + " FROM sys_user WHERE username IN (" + marks + ")", USER_ROW_MAPPER, chunk.toArray())) {
                if (u.displayName() != null && !u.displayName().isBlank()) {
                    out.put(u.username(), u.displayName());
                }
            }
        }
        return out;
    }

    /** 同上，按用户 id 查（issue 的指派人、时间线里的指派事件记的是 id）。键是 id 的十进制字符串。 */
    public Map<String, String> displayNamesByIds(Collection<Long> ids) {
        Map<String, String> out = new LinkedHashMap<>();
        for (User u : findUsernamesByIds(ids)) {
            if (u.displayName() != null && !u.displayName().isBlank()) {
                out.put(String.valueOf(u.id()), u.displayName());
            }
        }
        return out;
    }

    /**
     * 用户 id → 用户名，键同上。时间线里的指派事件只记了 id：人没填姓名时，页面拿它退回显示用户名，
     * 不用再去拉一次通讯录对（人多的团队通讯录一页拉不全，页面上会出现「成员#42」）。
     */
    public Map<String, String> usernamesByIds(Collection<Long> ids) {
        Map<String, String> out = new LinkedHashMap<>();
        for (User u : findUsernamesByIds(ids)) {
            out.put(String.valueOf(u.id()), u.username());
        }
        return out;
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
        return new User(id, username, role, "INVITED", null, null);
    }

    /** 创建待激活账号并登记姓名（2026-12-15）。 */
    public User saveInvited(String username, String role, String tokenHash, long expiresAt, String projectId,
                            String displayName) {
        User user = saveInvited(username, role, tokenHash, expiresAt, projectId);
        setDisplayName(user.id(), displayName);
        return findById(user.id()).orElse(user);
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
        return jdbc.query("SELECT id, username, role, status, created_at, " + displayNameSelect()
                + " FROM sys_user ORDER BY id", USER_ROW_MAPPER);
    }

    public Optional<User> findById(Long id) {
        return jdbc.query("SELECT id, username, role, status, created_at, " + displayNameSelect()
                + " FROM sys_user WHERE id = ?", USER_ROW_MAPPER, id).stream().findFirst();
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
     * 非空按「用户名子串、姓名子串 或 精确 id」匹配，完全同名优先。
     */
    public List<User> searchDirectory(String query, int limit) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return jdbc.query("""
                    SELECT id, username, role, status, created_at, %s FROM sys_user
                    WHERE status IN ('ACTIVE', 'INVITED')
                    ORDER BY CASE status WHEN 'ACTIVE' THEN 0 ELSE 1 END, username
                    LIMIT ?
                    """.formatted(displayNameSelect()), USER_ROW_MAPPER, limit);
        }
        String lower = q.toLowerCase();
        Long id = q.matches("\\d{1,18}") ? Long.parseLong(q) : null;
        StringBuilder sql = new StringBuilder("""
                SELECT id, username, role, status, created_at, %s FROM sys_user
                WHERE status IN ('ACTIVE', 'INVITED')
                  AND (LOWER(username) LIKE ? ESCAPE '\\'
                   OR %s LIKE ? ESCAPE '\\'
                """.formatted(displayNameSelect(), displayNameColumnExpr()));
        List<Object> args = new ArrayList<>();
        args.add("%" + escapeLike(lower) + "%");
        // SQLite 的 LIKE 对 ASCII 字母不分大小写，姓名列用同一个模式即可
        args.add("%" + escapeLike(lower) + "%");
        if (id != null) {
            sql.append(" OR id = ?");
            args.add(id);
        }
        sql.append(") ORDER BY (LOWER(username) = ?) DESC, (%s = ?) DESC, LENGTH(username), username LIMIT ?");
        args.add(lower);
        args.add(q);
        args.add(limit);
        return jdbc.query(sql.toString().formatted(displayNameColumnExpr()), USER_ROW_MAPPER, args.toArray());
    }

    /**
     * P1-10（2026-12-18 体验轮）：项目成员通讯录——指派/筛选下拉只列团队成员，
     * 不再把全平台账号（rel_*、管理员、别组的人）混进来让负责人选错人。
     */
    public List<User> searchMembersOfProject(String projectId, String query, int limit) {
        String q = query == null ? "" : query.trim();
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("""
                SELECT u.id, u.username, u.role, u.status, u.created_at, %s FROM sys_user u
                JOIN sys_project_member m ON m.user_id = u.id
                WHERE m.project_id = ? AND m.status = 'APPROVED'
                  AND u.status IN ('ACTIVE', 'INVITED')
                """.formatted(displayNameSelect()));
        args.add(projectId);
        if (!q.isEmpty()) {
            String lower = q.toLowerCase();
            sql.append("AND (LOWER(u.username) LIKE ? ESCAPE '\\' OR %s LIKE ? ESCAPE '\\' OR u.id = ?) ")
                    .append("ORDER BY (LOWER(u.username) = ?) DESC, u.username LIMIT ?");
            args.add("%" + escapeLike(lower) + "%");
            args.add("%" + escapeLike(lower) + "%");
            Long id = q.matches("\\d{1,18}") ? Long.parseLong(q) : -1L;
            args.add(id);
            args.add(lower);
        } else {
            sql.append("ORDER BY u.username LIMIT ?");
        }
        args.add(limit);
        return jdbc.query(sql.toString().formatted(displayNameColumnExpr()), USER_ROW_MAPPER, args.toArray());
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
            out.addAll(jdbc.query("SELECT id, username, role, status, created_at, " + displayNameSelect()
                    + " FROM sys_user WHERE id IN (" + marks + ")",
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

    /** 重发邀请：给待激活账号换一枚新令牌（旧的立即作废）。仅 INVITED 状态生效。 */
    public boolean reinvite(Long id, String tokenHash, long expiresAt) {
        int rows = jdbc.update("""
                        UPDATE sys_user SET invite_token = ?, invite_expires_at = ?, updated_at = strftime('%s','now')
                        WHERE id = ? AND status = 'INVITED'
                        """,
                tokenHash, expiresAt, id);
        return rows > 0;
    }

    /** 待激活账号邀请时绑定的项目（激活时成员身份随之生效）；没有返回空。 */
    public Optional<String> findInviteProjectId(Long id) {
        List<String> rows = jdbc.query("SELECT invite_project_id FROM sys_user WHERE id = ? AND status = 'INVITED'",
                (rs, rowNum) -> rs.getString("invite_project_id"), id);
        return rows.isEmpty() || rows.get(0) == null ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 删除从没激活过的账号（邀请发错了人）。已经在用的账号有各种记录引用着，只能禁用、不能删。 */
    public boolean deleteInvited(Long id) {
        int rows = jdbc.update("DELETE FROM sys_user WHERE id = ? AND status = 'INVITED'", id);
        return rows > 0;
    }
}
