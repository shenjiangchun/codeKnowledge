package com.huawei.hisi.service;

import com.huawei.hisi.service.channel.NotificationChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 渠道分发（v7.0 M1.9）：通知落库后同源推全部渠道；单渠道异常不阻塞业务。
 */
class NotificationChannelDispatchTest {

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE team_notification (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, user_id INTEGER NOT NULL,
                    type TEXT NOT NULL, issue_id INTEGER, task_id INTEGER, body TEXT,
                    read_at INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')))
                """);
        // 收件箱列表会关联 team_issue 带出所属项目和项目内序号（点通知直达那条 issue），内存库里也要有这张表
        jdbc.execute("""
                CREATE TABLE team_issue (
                    id INTEGER PRIMARY KEY, identifier INTEGER NOT NULL, project_id TEXT NOT NULL)
                """);
    }

    @Test
    @DisplayName("notify 后同源推全部渠道，深链带项目参数；单渠道异常不影响其它渠道")
    void notifyDispatchesToAllChannelsWithDeepLink() {
        NotificationChannel welink = mock(NotificationChannel.class);
        when(welink.name()).thenReturn("welink");
        NotificationChannel email = mock(NotificationChannel.class);
        when(email.name()).thenReturn("email");
        NotificationChannel broken = mock(NotificationChannel.class);
        when(broken.name()).thenReturn("broken");
        org.mockito.Mockito.doThrow(new RuntimeException("boom")).when(broken)
                .push(org.mockito.ArgumentMatchers.any());

        NotificationService service = new NotificationService(jdbc, mock(com.huawei.hisi.repository.UserRepository.class),
                mock(com.huawei.hisi.repository.ProjectRepository.class), List.of(welink, email, broken), null);

        service.notify(1L, NotificationService.TYPE_ASSIGNED, 9L, null, "已指派给你", "p1");

        ArgumentCaptor<NotificationChannel.NotificationEvent> captor =
                ArgumentCaptor.forClass(NotificationChannel.NotificationEvent.class);
        verify(welink, times(1)).push(captor.capture());
        verify(email, times(1)).push(org.mockito.ArgumentMatchers.any());
        NotificationChannel.NotificationEvent event = captor.getValue();
        assertEquals("ASSIGNED", event.type());
        assertEquals("已指派给你", event.body());
        assertTrue(event.deepLink().contains("project=p1"), event.deepLink());

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM team_notification", Integer.class));
        assertEquals(0, new ArrayList<>(service.listMine(2L)).size());
    }
}
