package com.huawei.hisi.repository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 渠道投递记录（v7.0 M1.9）：WeLink/邮件桩的模拟件落库，E2E 与页面据此验证推送。
 */
@Repository
public class NotificationDeliveryRepository {

    private final JdbcTemplate jdbc;

    public NotificationDeliveryRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Delivery(Long id, String channel, String type, String body,
                           String deepLink, Long createdAt) {}

    private static final RowMapper<Delivery> ROW_MAPPER = (rs, rowNum) ->
            new Delivery(rs.getLong("id"), rs.getString("channel"), rs.getString("type"),
                    rs.getString("body"), rs.getString("deep_link"), rs.getLong("created_at"));

    public void record(String channel, String type, String body, String deepLink) {
        jdbc.update("""
                INSERT INTO team_notification_delivery (channel, type, body, deep_link)
                VALUES (?, ?, ?, ?)
                """, channel, type, body, deepLink);
    }

    public List<Delivery> listRecent(int limit) {
        return jdbc.query("""
                SELECT id, channel, type, body, deep_link, created_at
                FROM team_notification_delivery ORDER BY id DESC LIMIT ?
                """, ROW_MAPPER, limit);
    }
}
