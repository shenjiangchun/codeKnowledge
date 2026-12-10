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
 * 平台级定时自动化仓储（v7.0 M2.5，team_schedule / team_schedule_run）。
 * 一次性/周期触发任务（分析/建图/修复），可暂停/删除，执行记录保留可查。
 */
@Repository
public class ScheduleRepository {

    private final JdbcTemplate jdbc;

    public ScheduleRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Schedule(Long id, String name, String workKind, String triggerKind, String condition,
                           Long agentId, Long issueId, boolean active, Long lastRunAt, Long createdAt) {}

    public record ScheduleRun(Long id, Long scheduleId, Long taskId, String status, String note, Long createdAt) {}

    private static final RowMapper<Schedule> SCHEDULE_MAPPER = (rs, n) ->
            new Schedule(rs.getLong("id"), rs.getString("name"), rs.getString("work_kind"),
                    rs.getString("trigger_kind"), rs.getString("condition"),
                    rs.getLong("agent_id") == 0 ? null : rs.getLong("agent_id"),
                    rs.getLong("issue_id") == 0 ? null : rs.getLong("issue_id"),
                    rs.getInt("active") != 0,
                    rs.getLong("last_run_at") == 0 ? null : rs.getLong("last_run_at"),
                    rs.getLong("created_at"));

    private static final RowMapper<ScheduleRun> RUN_MAPPER = (rs, n) ->
            new ScheduleRun(rs.getLong("id"), rs.getLong("schedule_id"),
                    rs.getLong("task_id") == 0 ? null : rs.getLong("task_id"),
                    rs.getString("status"), rs.getString("note"), rs.getLong("created_at"));

    public Schedule create(String name, String workKind, String triggerKind, String condition,
                           Long agentId, Long issueId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_schedule (name, work_kind, trigger_kind, condition, agent_id, issue_id)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, workKind);
            ps.setString(3, triggerKind);
            ps.setString(4, condition == null ? "{}" : condition);
            if (agentId == null) {
                ps.setNull(5, java.sql.Types.INTEGER);
            } else {
                ps.setLong(5, agentId);
            }
            if (issueId == null) {
                ps.setNull(6, java.sql.Types.INTEGER);
            } else {
                ps.setLong(6, issueId);
            }
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Schedule> findById(Long id) {
        return jdbc.query("SELECT * FROM team_schedule WHERE id = ?", SCHEDULE_MAPPER, id).stream().findFirst();
    }

    public List<Schedule> findAll() {
        return jdbc.query("SELECT * FROM team_schedule ORDER BY id", SCHEDULE_MAPPER);
    }

    public List<Schedule> listActive() {
        return jdbc.query("SELECT * FROM team_schedule WHERE active = 1 ORDER BY id", SCHEDULE_MAPPER);
    }

    public void setActive(Long id, boolean active) {
        jdbc.update("UPDATE team_schedule SET active = ? WHERE id = ?", active ? 1 : 0, id);
    }

    public void markRun(Long id, long now) {
        jdbc.update("UPDATE team_schedule SET last_run_at = ? WHERE id = ?", now, id);
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_schedule WHERE id = ?", id);
        return rows > 0;
    }

    public ScheduleRun recordRun(Long scheduleId, Long taskId, String status, String note) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_schedule_run (schedule_id, task_id, status, note)
                    VALUES (?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, scheduleId);
            if (taskId == null) {
                ps.setNull(2, java.sql.Types.INTEGER);
            } else {
                ps.setLong(2, taskId);
            }
            ps.setString(3, status);
            ps.setString(4, note);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return jdbc.query("SELECT * FROM team_schedule_run WHERE id = ?", RUN_MAPPER, id).get(0);
    }

    public List<ScheduleRun> listRuns(Long scheduleId) {
        return jdbc.query("SELECT * FROM team_schedule_run WHERE schedule_id = ? ORDER BY id DESC",
                RUN_MAPPER, scheduleId);
    }
}
