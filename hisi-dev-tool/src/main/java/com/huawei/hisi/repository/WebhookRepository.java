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
 * CodeHub MR webhook 仓储（v7.0 M2.6，team_webhook / team_webhook_delivery）。
 * 配置：project_id/secret/events；投递幂等：UNIQUE(webhook_id, event_uuid)。
 */
@Repository
public class WebhookRepository {

    private final JdbcTemplate jdbc;

    public WebhookRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Webhook(Long id, String projectId, String secret, String events,
                          boolean active, Long createdAt) {}

    public record Delivery(Long id, Long webhookId, String eventUuid, String kind,
                           Long issueId, Long createdAt) {}

    private static final RowMapper<Webhook> WEBHOOK_MAPPER = (rs, n) ->
            new Webhook(rs.getLong("id"), rs.getString("project_id"), rs.getString("secret"),
                    rs.getString("events"), rs.getInt("active") != 0, rs.getLong("created_at"));

    private static final RowMapper<Delivery> DELIVERY_MAPPER = (rs, n) ->
            new Delivery(rs.getLong("id"), rs.getLong("webhook_id"), rs.getString("event_uuid"),
                    rs.getString("kind"), rs.getLong("issue_id") == 0 ? null : rs.getLong("issue_id"),
                    rs.getLong("created_at"));

    public Webhook create(String projectId, String secret, String events) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_webhook (project_id, secret, events)
                    VALUES (?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, projectId);
            ps.setString(2, secret);
            ps.setString(3, events == null ? "merge_request" : events);
            return ps;
        }, keyHolder);
        Long id = keyHolder.getKey() == null ? null : keyHolder.getKey().longValue();
        return findById(id).orElseThrow();
    }

    public Optional<Webhook> findById(Long id) {
        return jdbc.query("SELECT * FROM team_webhook WHERE id = ?", WEBHOOK_MAPPER, id).stream().findFirst();
    }

    public Optional<Webhook> findActiveByProject(String projectId) {
        return jdbc.query("SELECT * FROM team_webhook WHERE project_id = ? AND active = 1",
                WEBHOOK_MAPPER, projectId).stream().findFirst();
    }

    public boolean update(Long id, String secret, String events, Boolean active) {
        int rows = jdbc.update("""
                UPDATE team_webhook
                SET secret = COALESCE(?, secret), events = COALESCE(?, events), active = COALESCE(?, active)
                WHERE id = ?
                """, secret, events, active == null ? null : (active ? 1 : 0), id);
        return rows > 0;
    }

    public boolean delete(Long id) {
        int rows = jdbc.update("DELETE FROM team_webhook WHERE id = ?", id);
        return rows > 0;
    }

    /** 幂等记录：INSERT OR IGNORE，已存在返回 false（重复投递）。 */
    public boolean recordDelivery(Long webhookId, String eventUuid, String kind, Long issueId) {
        int rows = jdbc.update("""
                INSERT OR IGNORE INTO team_webhook_delivery (webhook_id, event_uuid, kind, issue_id)
                VALUES (?, ?, ?, ?)
                """, webhookId, eventUuid, kind, issueId);
        return rows > 0;
    }

    public List<Delivery> listDeliveries(Long webhookId) {
        return jdbc.query("SELECT * FROM team_webhook_delivery WHERE webhook_id = ? ORDER BY id DESC",
                DELIVERY_MAPPER, webhookId);
    }
}
