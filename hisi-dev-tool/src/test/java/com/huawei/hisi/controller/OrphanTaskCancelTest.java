package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.runtime.OrphanTaskJanitor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 智能体被删除后，它名下排队中的任务自动取消（2026-12-21）。
 * 2026-12-20 真机（docs/23 §8.6）：研究环境里 3 条任务排了 4 天，智能体早就删了，卡片上写着「智能体已不存在…可以取消」等人来点。
 * 删除接口一并取消它名下排队中的；每次启动再兜一次底，收掉在这之前留下的。已被认领或在跑的不碰。
 */
class OrphanTaskCancelTest {

    private JdbcTemplate jdbc;
    private AgentRepository agentRepository;
    private RuntimeRepository runtimeRepository;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : List.of(
                """
                CREATE TABLE team_agent (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT, instructions TEXT,
                    model TEXT, skills TEXT, access TEXT, runtime_id INTEGER, max_concurrent INTEGER DEFAULT 1,
                    plugins TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                "CREATE TABLE sys_user (id INTEGER PRIMARY KEY AUTOINCREMENT, username TEXT, password TEXT, role TEXT, status TEXT, created_at INTEGER DEFAULT 0)",
                // 和 SQLiteSchemaInitializer 里的建表语句一致（findTaskById 是 SELECT *，列要齐）
                """
                CREATE TABLE team_task (
                    id                 INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id           INTEGER,
                    runtime_id         INTEGER,
                    issue_id           INTEGER,
                    status             TEXT NOT NULL DEFAULT 'queued',
                    task_token_hash    TEXT,
                    dispatched_at      INTEGER,
                    lease_expires_at   INTEGER,
                    started_at         INTEGER,
                    last_heartbeat_at  INTEGER,
                    grace_deadline_at  INTEGER,
                    cancel_requested   INTEGER DEFAULT 0,
                    failure_reason     TEXT,
                    prior_task_id      INTEGER,
                    task_token_expires_at INTEGER,
                    created_at         INTEGER DEFAULT (strftime('%s','now')),
                    updated_at         INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        agentRepository = new AgentRepository(jdbc);
        runtimeRepository = new RuntimeRepository(jdbc);
        controller = new AgentController(agentRepository, new UserRepository(jdbc), new ObjectMapper(), runtimeRepository);
    }

    private MockHttpServletRequest request(String username, boolean admin) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(SecurityContext.ATTR_NAME, new SecurityContext(username, admin ? "ADMIN" : "MEMBER"));
        return req;
    }

    private Long createAgent(String owner, String name) {
        ApiResponse<AgentRepository.Agent> resp = controller.create(request(owner, false),
                Map.of("name", name, "access", "OWNER"));
        assertEquals(200, resp.getCode());
        return resp.getData().id();
    }

    private Long createTask(Long agentId, String status) {
        jdbc.update("INSERT INTO team_task (agent_id, status) VALUES (?, ?)", agentId, status);
        return jdbc.queryForObject("SELECT MAX(id) FROM team_task", Long.class);
    }

    private RuntimeRepository.TaskRow task(Long id) {
        return runtimeRepository.findTaskById(id).orElseThrow();
    }

    @Test
    @DisplayName("删除智能体：它名下排队中的任务一并取消并写明原因；已被认领、在跑的、别的智能体的不受影响")
    void deletingAnAgentCancelsItsQueuedTasksOnly() {
        Long a = createAgent("alice", "代码助手");
        Long b = createAgent("alice", "评审助手");
        Long queued = createTask(a, RuntimeRepository.STATUS_QUEUED);
        Long dispatched = createTask(a, RuntimeRepository.STATUS_DISPATCHED);
        Long running = createTask(a, RuntimeRepository.STATUS_RUNNING);
        Long otherQueued = createTask(b, RuntimeRepository.STATUS_QUEUED);

        ApiResponse<Map<String, Object>> resp = controller.delete(request("alice", false), a);

        assertEquals(200, resp.getCode());
        assertEquals(1, resp.getData().get("cancelledTasks"));
        assertEquals(RuntimeRepository.STATUS_CANCELLED, task(queued).status());
        assertEquals(RuntimeRepository.ORPHAN_TASK_REASON, task(queued).failureReason());
        assertEquals(RuntimeRepository.STATUS_DISPATCHED, task(dispatched).status(), "已被执行位置认领的不碰");
        assertEquals(RuntimeRepository.STATUS_RUNNING, task(running).status(), "在跑的不碰");
        assertEquals(RuntimeRepository.STATUS_QUEUED, task(otherQueued).status(), "别的智能体的不碰");
    }

    @Test
    @DisplayName("没有排队任务的智能体：照常删除，响应里取消条数是 0")
    void deletingAnAgentWithoutQueuedTasksReportsZero() {
        Long a = createAgent("alice", "代码助手");
        Long running = createTask(a, RuntimeRepository.STATUS_RUNNING);

        ApiResponse<Map<String, Object>> resp = controller.delete(request("alice", false), a);

        assertEquals(200, resp.getCode());
        assertEquals(0, resp.getData().get("cancelledTasks"));
        assertEquals(RuntimeRepository.STATUS_RUNNING, task(running).status());
    }

    @Test
    @DisplayName("启动兜底：智能体已经不存在的排队任务取消；没绑智能体的、智能体已不存在但在跑的不动")
    void startupSweepCancelsOnlyQueuedTasksOfMissingAgents() {
        Long a = createAgent("alice", "代码助手");
        jdbc.update("DELETE FROM team_agent WHERE id = ?", a);   // 在「删除时一并取消」上线之前删掉的
        Long orphanQueued = createTask(a, RuntimeRepository.STATUS_QUEUED);
        Long orphanRunning = createTask(a, RuntimeRepository.STATUS_RUNNING);
        Long noAgent = createTask(null, RuntimeRepository.STATUS_QUEUED);
        Long b = createAgent("bob", "评审助手");
        Long liveQueued = createTask(b, RuntimeRepository.STATUS_QUEUED);

        new OrphanTaskJanitor(runtimeRepository).onReady();

        assertEquals(RuntimeRepository.STATUS_CANCELLED, task(orphanQueued).status());
        assertEquals(RuntimeRepository.ORPHAN_TASK_REASON, task(orphanQueued).failureReason());
        assertEquals(RuntimeRepository.STATUS_RUNNING, task(orphanRunning).status(), "在跑的有人管，不碰");
        assertEquals(RuntimeRepository.STATUS_QUEUED, task(noAgent).status(), "没绑智能体的任务不归这里管");
        assertEquals(RuntimeRepository.STATUS_QUEUED, task(liveQueued).status());
        // 再扫一次是幂等的：已经取消的不会重复计数
        assertEquals(0, runtimeRepository.cancelQueuedWhoseAgentIsMissing(RuntimeRepository.ORPHAN_TASK_REASON));
    }
}
