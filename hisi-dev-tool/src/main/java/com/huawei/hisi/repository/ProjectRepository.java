package com.huawei.hisi.repository;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 项目注册表仓储（sys_project / sys_project_member，v6.0 team-platform）。
 */
@Repository
public class ProjectRepository {

    public static final String ROLE_LEAD = "LEAD";
    public static final String ROLE_MEMBER = "MEMBER";

    public static final String VISIBILITY_PRIVATE = "PRIVATE";
    public static final String VISIBILITY_TEAM = "TEAM";

    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_PENDING = "PENDING";

    private final JdbcTemplate jdbc;

    public ProjectRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<Project> PROJECT_ROW_MAPPER = (rs, rowNum) ->
            new Project(rs.getString("id"), rs.getString("name"),
                    rs.getString("codehub_url"), rs.getString("canonical_root"),
                    rs.getString("git_branch_default"), rs.getString("created_by"),
                    rs.getLong("created_at"), rs.getLong("updated_at"),
                    rs.getString("visibility"));

    private static final RowMapper<ProjectMember> MEMBER_ROW_MAPPER = (rs, rowNum) ->
            new ProjectMember(rs.getLong("id"), rs.getString("project_id"),
                    rs.getLong("user_id"), rs.getString("username"),
                    rs.getString("role"), rs.getString("status"), rs.getLong("created_at"));

    public void insert(Project project) {
        if (hasColumn("sys_project", "project_key")) {
            String key = uniqueProjectKey(project.name(), project.id());
            jdbc.update("""
                    INSERT INTO sys_project (id, name, codehub_url, canonical_root, git_branch_default, created_by, visibility, project_key)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    project.id(), project.name(), project.codehubUrl(), project.canonicalRoot(),
                    project.gitBranchDefault(), project.createdBy(), project.visibility(), key);
            return;
        }
        jdbc.update("""
                INSERT INTO sys_project (id, name, codehub_url, canonical_root, git_branch_default, created_by, visibility)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                project.id(), project.name(), project.codehubUrl(), project.canonicalRoot(),
                project.gitBranchDefault(), project.createdBy(), project.visibility());
    }

    /** v8：项目稳定键（slug），同名项目自动加数字后缀。 */
    private String uniqueProjectKey(String name, String id) {
        String base = com.huawei.hisi.v8.V8Identity.slugify(name == null || name.isBlank() ? id : name);
        String key = base;
        int n = 1;
        while (true) {
            Integer cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM sys_project WHERE project_key = ? AND id <> ?", Integer.class, key, id);
            if (cnt == null || cnt == 0) {
                return key;
            }
            n++;
            key = base + "-" + n;
        }
    }

    public boolean hasColumn(String table, String column) {
        try {
            Integer count = jdbc.queryForObject(
                    "SELECT count(*) FROM pragma_table_info(?) WHERE name = ?", Integer.class, table, column);
            return count != null && count > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public Optional<Project> findById(String id) {
        List<Project> rows = jdbc.query("""
                SELECT id, name, codehub_url, canonical_root, git_branch_default, created_by, created_at, updated_at, visibility
                FROM sys_project WHERE id = ?
                """,
                PROJECT_ROW_MAPPER, id);
        return rows.stream().findFirst();
    }

    public List<Project> findAll() {
        return jdbc.query("""
                SELECT id, name, codehub_url, canonical_root, git_branch_default, created_by, created_at, updated_at, visibility
                FROM sys_project ORDER BY created_at
                """,
                PROJECT_ROW_MAPPER);
    }

    /** 用户可见的项目：成员（APPROVED）可及 + TEAM 可见性可及（v7.0 M1）。 */
    public List<Project> findAllVisibleTo(Long userId) {
        return jdbc.query("""
                SELECT p.id, p.name, p.codehub_url, p.canonical_root, p.git_branch_default,
                       p.created_by, p.created_at, p.updated_at, p.visibility
                FROM sys_project p
                WHERE p.visibility = ?
                   OR p.id IN (SELECT m.project_id FROM sys_project_member m
                               WHERE m.user_id = ? AND m.status IN ('APPROVED', 'PENDING'))
                ORDER BY p.created_at
                """,
                PROJECT_ROW_MAPPER, VISIBILITY_TEAM, userId);
    }

    public boolean exists(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    public boolean update(String id, String name, String codehubUrl, String canonicalRoot,
                          String gitBranchDefault, String visibility) {
        int rows = jdbc.update("""
                UPDATE sys_project
                SET name = ?, codehub_url = ?, canonical_root = ?, git_branch_default = ?,
                    visibility = ?, updated_at = strftime('%s','now')
                WHERE id = ?
                """,
                name, codehubUrl, canonicalRoot, gitBranchDefault, visibility, id);
        return rows > 0;
    }

    /** 删除项目并级联清理成员关系。 */
    public void delete(String id) {
        jdbc.update("DELETE FROM sys_project_member WHERE project_id = ?", id);
        jdbc.update("DELETE FROM sys_project WHERE id = ?", id);
    }

    // ──────────────────────────── 成员关系 ────────────────────────────

    /** 新增或更新成员（同项目同用户唯一，重复任命覆盖角色）并置为已审批。 */
    public void upsertMember(String projectId, Long userId, String role) {
        jdbc.update("""
                INSERT INTO sys_project_member (project_id, user_id, role, status)
                VALUES (?, ?, ?, 'APPROVED')
                ON CONFLICT(project_id, user_id) DO UPDATE SET role = excluded.role, status = 'APPROVED'
                """,
                projectId, userId, role);
    }

    /** 成员自行申请入项目：仅当尚无成员关系时落一条 PENDING（v7.0 M1 负责人审批）。 */
    public void applyMember(String projectId, Long userId) {
        jdbc.update("""
                INSERT INTO sys_project_member (project_id, user_id, role, status)
                VALUES (?, ?, 'MEMBER', 'PENDING')
                ON CONFLICT(project_id, user_id) DO NOTHING
                """,
                projectId, userId);
    }

    public List<ProjectMember> listMembers(String projectId) {
        return jdbc.query("""
                SELECT m.id, m.project_id, m.user_id, u.username, m.role, m.status, m.created_at
                FROM sys_project_member m LEFT JOIN sys_user u ON u.id = m.user_id
                WHERE m.project_id = ?
                ORDER BY m.id
                """,
                MEMBER_ROW_MAPPER, projectId);
    }

    public Optional<ProjectMember> findMember(String projectId, Long userId) {
        List<ProjectMember> rows = jdbc.query("""
                SELECT m.id, m.project_id, m.user_id, u.username, m.role, m.status, m.created_at
                FROM sys_project_member m LEFT JOIN sys_user u ON u.id = m.user_id
                WHERE m.project_id = ? AND m.user_id = ?
                """,
                MEMBER_ROW_MAPPER, projectId, userId);
        return rows.stream().findFirst();
    }

    /** 一个用户在所有项目里的成员关系（含 PENDING）：项目列表页一次带回「我的身份」，不必逐个项目查。 */
    public List<ProjectMember> listMembershipsOf(Long userId) {
        return jdbc.query("""
                SELECT m.id, m.project_id, m.user_id, u.username, m.role, m.status, m.created_at
                FROM sys_project_member m LEFT JOIN sys_user u ON u.id = m.user_id
                WHERE m.user_id = ?
                ORDER BY m.id
                """,
                MEMBER_ROW_MAPPER, userId);
    }

    public boolean removeMember(String projectId, Long userId) {
        int rows = jdbc.update("DELETE FROM sys_project_member WHERE project_id = ? AND user_id = ?",
                projectId, userId);
        return rows > 0;
    }

    /** 调用者是否为该项目的 LEAD（负责人可管理本项目成员）。 */
    public boolean isLead(String projectId, Long userId) {
        Optional<ProjectMember> member = findMember(projectId, userId);
        return member.isPresent() && ROLE_LEAD.equals(member.get().role());
    }
}
