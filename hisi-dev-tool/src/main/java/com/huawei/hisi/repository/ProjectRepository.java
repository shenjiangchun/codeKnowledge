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

    private final JdbcTemplate jdbc;

    public ProjectRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final RowMapper<Project> PROJECT_ROW_MAPPER = (rs, rowNum) ->
            new Project(rs.getString("id"), rs.getString("name"),
                    rs.getString("codehub_url"), rs.getString("canonical_root"),
                    rs.getString("git_branch_default"), rs.getString("created_by"),
                    rs.getLong("created_at"), rs.getLong("updated_at"));

    private static final RowMapper<ProjectMember> MEMBER_ROW_MAPPER = (rs, rowNum) ->
            new ProjectMember(rs.getLong("id"), rs.getString("project_id"),
                    rs.getLong("user_id"), rs.getString("username"),
                    rs.getString("role"), rs.getLong("created_at"));

    public void insert(Project project) {
        jdbc.update("""
                INSERT INTO sys_project (id, name, codehub_url, canonical_root, git_branch_default, created_by)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                project.id(), project.name(), project.codehubUrl(), project.canonicalRoot(),
                project.gitBranchDefault(), project.createdBy());
    }

    public Optional<Project> findById(String id) {
        List<Project> rows = jdbc.query(
                "SELECT id, name, codehub_url, canonical_root, git_branch_default, created_by, created_at, updated_at FROM sys_project WHERE id = ?",
                PROJECT_ROW_MAPPER, id);
        return rows.stream().findFirst();
    }

    public List<Project> findAll() {
        return jdbc.query(
                "SELECT id, name, codehub_url, canonical_root, git_branch_default, created_by, created_at, updated_at FROM sys_project ORDER BY created_at",
                PROJECT_ROW_MAPPER);
    }

    public boolean exists(String id) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project WHERE id = ?", Integer.class, id);
        return count != null && count > 0;
    }

    public boolean update(String id, String name, String codehubUrl, String canonicalRoot, String gitBranchDefault) {
        int rows = jdbc.update("""
                UPDATE sys_project
                SET name = ?, codehub_url = ?, canonical_root = ?, git_branch_default = ?, updated_at = strftime('%s','now')
                WHERE id = ?
                """,
                name, codehubUrl, canonicalRoot, gitBranchDefault, id);
        return rows > 0;
    }

    /** 删除项目并级联清理成员关系。 */
    public void delete(String id) {
        jdbc.update("DELETE FROM sys_project_member WHERE project_id = ?", id);
        jdbc.update("DELETE FROM sys_project WHERE id = ?", id);
    }

    // ──────────────────────────── 成员关系 ────────────────────────────

    /** 新增或更新成员（同项目同用户唯一，重复任命覆盖角色）。 */
    public void upsertMember(String projectId, Long userId, String role) {
        jdbc.update("""
                INSERT INTO sys_project_member (project_id, user_id, role)
                VALUES (?, ?, ?)
                ON CONFLICT(project_id, user_id) DO UPDATE SET role = excluded.role
                """,
                projectId, userId, role);
    }

    public List<ProjectMember> listMembers(String projectId) {
        return jdbc.query("""
                SELECT m.id, m.project_id, m.user_id, u.username, m.role, m.created_at
                FROM sys_project_member m LEFT JOIN sys_user u ON u.id = m.user_id
                WHERE m.project_id = ?
                ORDER BY m.id
                """,
                MEMBER_ROW_MAPPER, projectId);
    }

    public Optional<ProjectMember> findMember(String projectId, Long userId) {
        List<ProjectMember> rows = jdbc.query("""
                SELECT m.id, m.project_id, m.user_id, u.username, m.role, m.created_at
                FROM sys_project_member m LEFT JOIN sys_user u ON u.id = m.user_id
                WHERE m.project_id = ? AND m.user_id = ?
                """,
                MEMBER_ROW_MAPPER, projectId, userId);
        return rows.stream().findFirst();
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
