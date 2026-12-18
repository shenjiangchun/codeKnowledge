package com.huawei.hisi.repository;

import lombok.RequiredArgsConstructor;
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
 * 成员申请建团队项目（2026-12-15）：普通成员没有建项目的权限，提申请后由管理员审批。
 * 通过时管理员照着申请去建项目，建完把 projectId 回填，申请人自动成为项目成员。
 */
@Repository
@RequiredArgsConstructor
public class ProjectRequestRepository {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";

    public record ProjectRequest(Long id, String projectName, String reason, Long requesterId,
                                 String status, String decidedBy, Long decidedAt, String comment,
                                 String projectId, Long createdAt) {
    }

    private static final RowMapper<ProjectRequest> MAPPER = (rs, n) -> new ProjectRequest(
            rs.getLong("id"), rs.getString("project_name"), rs.getString("reason"),
            rs.getLong("requester_id") == 0 ? null : rs.getLong("requester_id"),
            rs.getString("status"), rs.getString("decided_by"),
            rs.getLong("decided_at") == 0 ? null : rs.getLong("decided_at"),
            rs.getString("comment"), rs.getString("project_id"),
            rs.getLong("created_at"));

    private final JdbcTemplate jdbc;

    public ProjectRequest create(String projectName, String reason, Long requesterId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_project_request (project_name, reason, requester_id) VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectName);
            ps.setString(2, reason);
            ps.setLong(3, requesterId);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return id == null ? null : findById(id).orElseThrow();
    }

    public Optional<ProjectRequest> findById(Long id) {
        return jdbc.query("SELECT * FROM team_project_request WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    /** 同一个人就同一个项目名还有待处理的申请：不重复提。 */
    public boolean hasPending(String projectName, Long requesterId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM team_project_request
                WHERE project_name = ? AND requester_id = ? AND status = ?
                """, Integer.class, projectName, requesterId, STATUS_PENDING);
        return count != null && count > 0;
    }

    /** status 为空时给全部。 */
    public List<ProjectRequest> list(String status, Long requesterId) {
        if (requesterId == null) {
            return status == null || status.isBlank()
                    ? jdbc.query("SELECT * FROM team_project_request ORDER BY id DESC", MAPPER)
                    : jdbc.query("SELECT * FROM team_project_request WHERE status = ? ORDER BY id DESC", MAPPER, status);
        }
        return status == null || status.isBlank()
                ? jdbc.query("SELECT * FROM team_project_request WHERE requester_id = ? ORDER BY id DESC", MAPPER, requesterId)
                : jdbc.query("SELECT * FROM team_project_request WHERE requester_id = ? AND status = ? ORDER BY id DESC",
                        MAPPER, requesterId, status);
    }

    /** 审批：只能动待处理的申请。 */
    public boolean decide(Long id, String status, String decidedBy, String comment) {
        return jdbc.update("""
                        UPDATE team_project_request
                        SET status = ?, decided_by = ?, decided_at = strftime('%s','now'), comment = ?
                        WHERE id = ? AND status = ?
                        """, status, decidedBy, comment, id, STATUS_PENDING) > 0;
    }

    /** 通过并建完项目后回填。 */
    public boolean attachProject(Long id, String projectId) {
        return jdbc.update("UPDATE team_project_request SET project_id = ? WHERE id = ?", projectId, id) > 0;
    }
}
