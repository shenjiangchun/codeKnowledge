package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.model.ProjectMember;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 站内收件箱去重（2026-12-15 试用修复：收件箱里同一条通知出现两行）。
 * 真实内存 SQLite。
 */
class NotificationServiceDedupeTest {

    private JdbcTemplate jdbc;
    private NotificationService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of("""
                CREATE TABLE sys_user (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT NOT NULL UNIQUE, password TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'ACTIVE',
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """, """
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT, codehub_url TEXT, canonical_root TEXT, git_branch_default TEXT,
                    created_by TEXT, visibility TEXT, created_at INTEGER, updated_at INTEGER)
                """, """
                CREATE TABLE sys_project_member (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, user_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'MEMBER', status TEXT NOT NULL DEFAULT 'APPROVED',
                    created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (project_id, user_id))
                """, """
                CREATE TABLE team_notification (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, type TEXT NOT NULL,
                    issue_id INTEGER, task_id INTEGER, body TEXT, read_at INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        service = new NotificationService(jdbc, new UserRepository(jdbc), new ProjectRepository(jdbc), List.of(), null);
    }

    private int count(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM team_notification WHERE user_id = ?", Integer.class, userId);
    }

    @Test
    @DisplayName("同一个人、同一类、同一 issue、同一句话，一分钟内只留一条（有没有 issue 都一样）")
    void identicalNotificationsAreCollapsed() {
        service.notify(1L, NotificationService.TYPE_MENTION, 10L, null, "zhaolei 在评论中 @了你：看看", "p1");
        service.notify(1L, NotificationService.TYPE_MENTION, 10L, null, "zhaolei 在评论中 @了你：看看", "p1");
        service.notify(1L, NotificationService.TYPE_MENTION, 10L, null, "另一句话", "p1");
        service.notify(1L, NotificationService.TYPE_ASSIGNED, 10L, null, "zhaolei 在评论中 @了你：看看", "p1");
        service.notify(2L, NotificationService.TYPE_MENTION, 10L, null, "zhaolei 在评论中 @了你：看看", "p1");

        assertEquals(3, count(1L), "同句同类型去重；不同句子、不同类型各留一条");
        assertEquals(1, count(2L), "换个人不受影响");

        service.notify(1L, NotificationService.TYPE_SEAT_WARNING, null, null, "席位快满了");
        service.notify(1L, NotificationService.TYPE_SEAT_WARNING, null, null, "席位快满了");
        assertEquals(4, count(1L), "没有 issue 的通知同样去重");
    }

    @Test
    @DisplayName("通知裁决者：既是项目负责人又是管理员的同一个人只收一条")
    void decisionMakersAreNotifiedOnceEach() {
        UserRepository users = new UserRepository(jdbc);
        users.save("zhaolei", "x", "MEMBER");
        users.save("admin-lead", "x", "ADMIN");
        users.save("root", "x", "ADMIN");
        ProjectRepository projects = new ProjectRepository(jdbc);
        projects.insert(new Project("p1", "周报助手", null, null, "master", "root", 1L, 1L, "PRIVATE"));
        projects.upsertMember("p1", users.findByUsername("zhaolei").orElseThrow().id(), ProjectRepository.ROLE_LEAD);
        projects.upsertMember("p1", users.findByUsername("admin-lead").orElseThrow().id(), ProjectRepository.ROLE_LEAD);

        service.notifyDecisionMakers("p1", NotificationService.TYPE_DECISION_PENDING, 3L, null, "技术债待确认");

        assertEquals(1, count(users.findByUsername("zhaolei").orElseThrow().id()));
        assertEquals(1, count(users.findByUsername("admin-lead").orElseThrow().id()), "负责人 + 管理员：只收一条");
        assertEquals(1, count(users.findByUsername("root").orElseThrow().id()));
    }

    @Test
    @DisplayName("隔了一分钟以上的同句通知仍然保留（不是永久吞掉）")
    void oldIdenticalNotificationsDoNotBlockNewOnes() {
        service.notify(1L, NotificationService.TYPE_RUN_FAILED, 10L, 7L, "任务失败");
        jdbc.update("UPDATE team_notification SET created_at = created_at - 120 WHERE user_id = 1");
        service.notify(1L, NotificationService.TYPE_RUN_FAILED, 10L, 7L, "任务失败");

        assertEquals(2, count(1L));
    }
}
