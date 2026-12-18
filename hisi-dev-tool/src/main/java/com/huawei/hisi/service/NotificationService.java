package com.huawei.hisi.service;

import com.huawei.hisi.model.User;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.channel.NotificationChannel;
import com.huawei.hisi.websocket.team.TeamEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 站内收件箱（v7.0 M1.8）：四类事件（待我决策/指派给我/运行失败/MR 待评审）+ @提及。
 * WeLink/邮件推送经渠道抽象（1.9）从同一事件源出，桩实现写投递记录。
 */
@Slf4j
@Service
public class NotificationService {

    public static final String TYPE_DECISION_PENDING = "DECISION_PENDING";
    public static final String TYPE_ASSIGNED = "ASSIGNED";
    public static final String TYPE_RUN_FAILED = "RUN_FAILED";
    public static final String TYPE_MR_PENDING = "MR_PENDING";
    public static final String TYPE_MENTION = "MENTION";
    /** v7.0 M5.6：席位达上限提醒（通知 root）。 */
    public static final String TYPE_SEAT_WARNING = "SEAT_WARNING";
    /** 2026-12-15：成员申请建团队项目（通知管理员）；审批结果通知申请人。 */
    public static final String TYPE_PROJECT_REQUEST = "PROJECT_REQUEST";
    /** 申请加入项目被批准 / 被拒绝（2026-12-16 角色复测发现申请闭环零反馈） */
    public static final String TYPE_JOIN_APPROVED = "JOIN_APPROVED";
    public static final String TYPE_JOIN_REJECTED = "JOIN_REJECTED";

    private final JdbcTemplate jdbc;
    private final UserRepository userRepository;
    private final ProjectRepository projectRepository;
    private final List<NotificationChannel> channels;
    private final TeamEventPublisher teamEventPublisher;

    public NotificationService(JdbcTemplate jdbc, UserRepository userRepository,
                               ProjectRepository projectRepository, List<NotificationChannel> channels,
                               TeamEventPublisher teamEventPublisher) {
        this.jdbc = jdbc;
        this.userRepository = userRepository;
        this.projectRepository = projectRepository;
        this.channels = channels == null ? List.of() : channels;
        this.teamEventPublisher = teamEventPublisher;
    }

    /** projectId / identifier：关联 issue 所属的团队项目与项目内序号（v7.0 体验补全，收件箱点通知能跳到那条 issue）。 */
    public record Notification(Long id, Long userId, String type, Long issueId, Long taskId,
                               String body, Long readAt, Long createdAt, String projectId, Integer identifier) {}

    private static final RowMapper<Notification> ROW_MAPPER = (rs, rowNum) -> {
        Object identifier = rs.getObject("identifier");
        return new Notification(rs.getLong("id"), rs.getLong("user_id"), rs.getString("type"),
                rs.getLong("issue_id") == 0 ? null : rs.getLong("issue_id"),
                rs.getLong("task_id") == 0 ? null : rs.getLong("task_id"),
                rs.getString("body"), rs.getLong("read_at") == 0 ? null : rs.getLong("read_at"),
                rs.getLong("created_at"), rs.getString("project_id"),
                identifier == null ? null : ((Number) identifier).intValue());
    };

    public void notify(Long userId, String type, Long issueId, Long taskId, String body) {
        notify(userId, type, issueId, taskId, body, null);
    }

    public void notify(Long userId, String type, Long issueId, Long taskId, String body, String projectId) {
        if (userId == null) {
            return;
        }
        // 同一个人、同一类、同一 issue、同一句话，一分钟内只留一条
        // （双击提交、同一条评论里 @ 了两次、既是项目负责人又是管理员——收件箱里以前会出现两行一样的）
        if (isRecentDuplicate(userId, type, issueId, body)) {
            return;
        }
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO team_notification (user_id, type, issue_id, task_id, body)
                    VALUES (?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, type);
            if (issueId == null) {
                ps.setNull(3, java.sql.Types.INTEGER);
            } else {
                ps.setLong(3, issueId);
            }
            if (taskId == null) {
                ps.setNull(4, java.sql.Types.INTEGER);
            } else {
                ps.setLong(4, taskId);
            }
            ps.setString(5, body);
            return ps;
        }, keyHolder);
        // v7.0 M1.9：同源推渠道（WeLink/邮件桩 → 投递记录）
        String deepLink = projectId == null ? "/team/issues" : "/team/issues?project=" + projectId;
        NotificationChannel.NotificationEvent event =
                new NotificationChannel.NotificationEvent(type, body, deepLink);
        for (NotificationChannel channel : channels) {
            try {
                channel.push(event);
            } catch (Exception e) {
                log.warn("[Notification] 渠道 {} 推送失败（不阻塞业务）: {}", channel.name(), e.getMessage());
            }
        }
        // v7.0 M1.11：统一 WS 频道实时推送（订阅 user:<id> 的页面即时更新收件箱）
        if (teamEventPublisher != null) {
            try {
                teamEventPublisher.publish("user:" + userId, Map.of(
                        "kind", "notification",
                        "type", type,
                        "body", body,
                        "issueId", issueId == null ? "" : String.valueOf(issueId),
                        "createdAt", System.currentTimeMillis() / 1000));
            } catch (Exception e) {
                log.debug("[Notification] WS 推送失败: {}", e.getMessage());
            }
        }
    }

    private boolean isRecentDuplicate(Long userId, String type, Long issueId, String body) {
        try {
            Long count = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM team_notification
                    WHERE user_id = ? AND type = ? AND issue_id IS ? AND body = ? AND created_at >= ?
                    """, Long.class, userId, type, issueId, body, System.currentTimeMillis() / 1000 - DUPLICATE_WINDOW_SECONDS);
            return count != null && count > 0;
        } catch (Exception e) {
            // 查不了就不去重：宁可多一条，也不漏通知
            return false;
        }
    }

    private static final long DUPLICATE_WINDOW_SECONDS = 60;

    /** 项目负责人 + 全局管理员（待我决策/运行失败等面向裁决者的通知）；同一个人只通知一次。 */
    public void notifyDecisionMakers(String projectId, String type, Long issueId, Long taskId, String body) {
        java.util.Set<Long> notified = new java.util.LinkedHashSet<>();
        if (projectId != null) {
            for (var member : projectRepository.listMembers(projectId)) {
                if (ProjectRepository.ROLE_LEAD.equals(member.role()) && notified.add(member.userId())) {
                    notify(member.userId(), type, issueId, taskId, body, projectId);
                }
            }
        }
        for (User admin : userRepository.findAll()) {
            if ("ADMIN".equals(admin.role()) && notified.add(admin.id())) {
                notify(admin.id(), type, issueId, taskId, body, projectId);
            }
        }
    }

    public List<Notification> listMine(Long userId) {
        return jdbc.query("""
                SELECT n.id, n.user_id, n.type, n.issue_id, n.task_id, n.body, n.read_at, n.created_at,
                       i.project_id, i.identifier
                FROM team_notification n LEFT JOIN team_issue i ON i.id = n.issue_id
                WHERE n.user_id = ? ORDER BY n.id DESC LIMIT 200
                """, ROW_MAPPER, userId);
    }

    public long unreadCount(Long userId) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM team_notification WHERE user_id = ? AND read_at IS NULL",
                Long.class, userId);
        return count == null ? 0 : count;
    }

    public boolean markRead(Long userId, Long notificationId) {
        int rows = jdbc.update("""
                UPDATE team_notification SET read_at = strftime('%s','now')
                WHERE id = ? AND user_id = ? AND read_at IS NULL
                """, notificationId, userId);
        return rows > 0;
    }

    public int markAllRead(Long userId) {
        return jdbc.update("""
                UPDATE team_notification SET read_at = strftime('%s','now')
                WHERE user_id = ? AND read_at IS NULL
                """, userId);
    }
}
