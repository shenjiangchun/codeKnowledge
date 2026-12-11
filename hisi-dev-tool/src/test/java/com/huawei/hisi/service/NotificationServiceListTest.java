package com.huawei.hisi.service;

import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/**
 * 收件箱列表带出关联 issue 的团队项目与序号（v7.0 体验补全）：页面点一条通知能切到对应项目
 * 并直达那条 issue；没有关联 issue 的通知（如运行失败只带任务）这两个字段为空。
 */
class NotificationServiceListTest {

    private NotificationService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_notification (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL, type TEXT NOT NULL,
                    issue_id INTEGER, task_id INTEGER, body TEXT,
                    read_at INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        jdbc.execute("CREATE TABLE team_issue (id INTEGER PRIMARY KEY, identifier INTEGER NOT NULL, project_id TEXT NOT NULL)");
        jdbc.execute("INSERT INTO team_issue (id, identifier, project_id) VALUES (10, 3, 'p1')");
        service = new NotificationService(jdbc, mock(UserRepository.class), mock(ProjectRepository.class), List.of(), null);
    }

    @Test
    @DisplayName("带 issue 的通知回填 projectId 与项目内序号；不带的为空")
    void listCarriesIssueProjectAndIdentifier() {
        service.notify(7L, NotificationService.TYPE_ASSIGNED, 10L, null, "issue 已指派给你", "p1");
        service.notify(7L, NotificationService.TYPE_RUN_FAILED, null, 55L, "任务运行失败", null);

        List<NotificationService.Notification> mine = service.listMine(7L);
        assertEquals(2, mine.size());
        assertEquals("任务运行失败", mine.get(0).body(), "新的在前");
        assertNull(mine.get(0).projectId());
        assertNull(mine.get(0).identifier());

        assertEquals("issue 已指派给你", mine.get(1).body());
        assertEquals("p1", mine.get(1).projectId());
        assertEquals(3, mine.get(1).identifier());
    }

    @Test
    @DisplayName("issue 已被删除：通知保留，项目/序号为空")
    void issueGoneStillListsNotification() {
        service.notify(7L, NotificationService.TYPE_ASSIGNED, 999L, null, "指向已删除的 issue", "p1");
        List<NotificationService.Notification> mine = service.listMine(7L);
        assertEquals(1, mine.size());
        assertNull(mine.get(0).projectId());
    }
}
