package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.ScheduleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 平台级定时自动化（v7.0 M2.5）：once/periodic 触发任务 + 暂停/删除 + 执行记录保留。
 */
class ScheduleServiceTest {

    private JdbcTemplate jdbc;
    private ScheduleRepository repository;
    private RuntimeRepository runtimeRepository;
    private ScheduleService service;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_schedule (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, work_kind TEXT NOT NULL,
                    trigger_kind TEXT NOT NULL, condition TEXT NOT NULL DEFAULT '{}',
                    agent_id INTEGER, issue_id INTEGER, active INTEGER NOT NULL DEFAULT 1,
                    last_run_at INTEGER, created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_schedule_run (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, schedule_id INTEGER NOT NULL,
                    task_id INTEGER, status TEXT NOT NULL DEFAULT 'fired', note TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE team_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, agent_id INTEGER, runtime_id INTEGER,
                    issue_id INTEGER, status TEXT NOT NULL DEFAULT 'queued', task_token_hash TEXT, task_token_expires_at INTEGER,
                    dispatched_at INTEGER, lease_expires_at INTEGER, started_at INTEGER,
                    last_heartbeat_at INTEGER, grace_deadline_at INTEGER,
                    cancel_requested INTEGER DEFAULT 0, failure_reason TEXT, prior_task_id INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                // 触发前要看绑定的智能体还在不在
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT NOT NULL, name TEXT NOT NULL,
                    instructions TEXT, model TEXT, skills TEXT, access TEXT NOT NULL DEFAULT 'OWNER',
                    runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                // 触发后写一条系统消息（Piora 内核借鉴 P3）
                """
                CREATE TABLE team_task_message (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, task_id INTEGER NOT NULL, seq INTEGER NOT NULL,
                    type TEXT NOT NULL, content TEXT, output_truncated INTEGER DEFAULT 0, content_full TEXT,
                    dedup_key TEXT, created_at INTEGER DEFAULT (strftime('%s','now')), UNIQUE (task_id, seq))
                """)) {
            jdbc.execute(ddl);
        }
        jdbc.update("INSERT INTO team_agent (id, owner, name, access) VALUES (7, 'root', '定时任务的智能体', 'TEAM')");
        repository = new ScheduleRepository(jdbc);
        runtimeRepository = new RuntimeRepository(jdbc);
        service = new ScheduleService(repository, runtimeRepository, new ObjectMapper());
    }

    private ScheduleRepository.Schedule once(String name, long at) {
        return service.create(name, "analysis", ScheduleService.TRIGGER_ONCE,
                "{\"at\":" + at + "}", 7L, null);
    }

    @Test
    @DisplayName("参数校验：workKind/triggerKind/条件必填")
    void validation() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create("s", "bad_kind", "once", "{}", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("s", "analysis", "cron", "{}", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("s", "analysis", "once", "{}", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("s", "analysis", "periodic", "{}", null, null));
        assertThrows(IllegalArgumentException.class,
                () -> service.create("  ", "analysis", "once", "{\"at\":1}", null, null));
    }

    @Test
    @DisplayName("一次性：到期触发任务+记录执行+自动暂停；未到期不触发")
    void onceTrigger() {
        long now = System.currentTimeMillis() / 1000;
        ScheduleRepository.Schedule future = once("未来任务", now + 3600);
        service.sweep();
        assertEquals(0, runtimeRepository.listQueued().size(), "未到期不触发");

        ScheduleRepository.Schedule due = once("到期任务", now - 1);
        service.sweep();
        assertEquals(1, runtimeRepository.listQueued().size(), "到期触发任务");
        RuntimeRepository.TaskRow task = runtimeRepository.listQueued().get(0);
        assertEquals(7L, task.agentId());
        assertEquals(1, repository.listRuns(due.id()).size(), "执行记录落库");
        assertFalse(repository.findById(due.id()).orElseThrow().active(), "一次性触发即暂停");
        assertTrue(repository.findById(future.id()).orElseThrow().active(), "未到期保持激活");
    }

    @Test
    @DisplayName("周期：按 interval 到点触发；间隔内不重复")
    void periodicTrigger() {
        ScheduleRepository.Schedule periodic = service.create("周期任务", "kg_build",
                ScheduleService.TRIGGER_PERIODIC, "{\"intervalSeconds\":60}", null, null);
        service.sweep();
        assertEquals(1, runtimeRepository.listQueued().size(), "首次到点触发");
        service.sweep();
        assertEquals(1, runtimeRepository.listQueued().size(), "间隔内不重复触发");
        assertEquals(1, repository.listRuns(periodic.id()).size());
    }

    @Test
    @DisplayName("绑定的智能体已被删除：到点不建任务，记一条执行记录，规则停掉（否则一次性规则每到点都再试一次）")
    void fireIsSkippedWhenTheAgentWasDeleted() {
        long now = System.currentTimeMillis() / 1000;
        ScheduleRepository.Schedule due = once("智能体没了", now - 1);
        ScheduleRepository.Schedule periodic = service.create("周期也没了", "kg_build",
                ScheduleService.TRIGGER_PERIODIC, "{\"intervalSeconds\":60}", 7L, null);
        jdbc.update("DELETE FROM team_agent WHERE id = 7");

        service.sweep();

        assertEquals(0, runtimeRepository.listQueued().size(), "不建任务");
        assertFalse(repository.findById(due.id()).orElseThrow().active(), "一次性规则停掉");
        assertFalse(repository.findById(periodic.id()).orElseThrow().active(), "周期规则停掉");
        ScheduleRepository.ScheduleRun run = repository.listRuns(due.id()).get(0);
        assertEquals("failed", run.status());
        assertTrue(String.valueOf(run.note()).contains("智能体已被删除"), String.valueOf(run.note()));
    }

    @Test
    @DisplayName("暂停后不触发；恢复后触发；删除后记录保留可查")
    void pauseResumeDelete() {
        long now = System.currentTimeMillis() / 1000;
        ScheduleRepository.Schedule schedule = once("暂停任务", now - 1);

        assertTrue(service.pause(schedule.id()));
        service.sweep();
        assertEquals(0, runtimeRepository.listQueued().size(), "暂停后不触发");

        assertTrue(service.resume(schedule.id()));
        service.sweep();
        assertEquals(1, runtimeRepository.listQueued().size(), "恢复后触发");
        assertEquals(1, repository.listRuns(schedule.id()).size());

        assertTrue(service.delete(schedule.id()));
        assertTrue(service.list().stream().noneMatch(s -> s.id().equals(schedule.id())));
        assertEquals(1, repository.listRuns(schedule.id()).size(), "删除后执行记录保留可查");
        assertFalse(service.pause(schedule.id()), "已删除不可暂停");
    }
}
