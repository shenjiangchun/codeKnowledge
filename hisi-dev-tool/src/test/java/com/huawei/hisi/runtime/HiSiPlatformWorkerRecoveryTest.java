package com.huawei.hisi.runtime;

import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 平台重启后的任务收尾（真实内存 SQLite）。
 * 2026-12-19 真机：任务在回归阶段遇到后端重启，之后一直显示「回归 85%」，取消也只是置了个没人读的取消位。
 */
@DisplayName("平台重启后收尾运行中的任务")
class HiSiPlatformWorkerRecoveryTest {

    private JdbcTemplate jdbc;
    private RuntimeRepository repository;
    private RuntimeProtocolService protocolService;
    private HiSiPlatformWorker worker;
    private long platformRuntimeId;
    private long memberRuntimeId;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource dataSource =
                new SingleConnectionDataSource("jdbc:sqlite::memory:", "", "", true);
        dataSource.setDriverClassName("org.sqlite.JDBC");
        jdbc = new JdbcTemplate(dataSource);
        for (String ddl : new String[] {
                """
                CREATE TABLE team_runtime (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, owner TEXT, name TEXT NOT NULL,
                    version TEXT, token_hash TEXT, status TEXT NOT NULL DEFAULT 'ONLINE',
                    last_seen_at INTEGER, token_expires_at INTEGER, location TEXT DEFAULT 'local',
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
                """
        }) {
            jdbc.execute(ddl);
        }
        repository = new RuntimeRepository(jdbc);
        // 收尾只走仓库与 fail；唤醒服务在这条链路上不参与
        protocolService = new RuntimeProtocolService(repository, jdbc, null);
        platformRuntimeId = protocolService.register("root", HiSiPlatformWorker.PLATFORM_RUNTIME_NAME, "7.0.0", "platform").runtimeId();
        memberRuntimeId = protocolService.register("p4_dev", "预订团队·开发的电脑", "1.0").runtimeId();
        worker = new HiSiPlatformWorker(repository, protocolService, null, null, 1);
    }

    @AfterEach
    void tearDown() {
        worker.shutdown();
    }

    private long task(long runtimeId, String status) {
        long id = repository.createTask(null, null, null).id();
        repository.setStatus(id, status, null);
        jdbc.update("UPDATE team_task SET runtime_id = ? WHERE id = ?", runtimeId, id);
        return id;
    }

    private RuntimeRepository.TaskRow row(long id) {
        return repository.findTaskById(id).orElseThrow();
    }

    @Test
    @DisplayName("重启前留在「运行中」的平台任务判失败并写明可重试")
    void runningPlatformTasksFailWithRetryHint() {
        long inRegression = task(platformRuntimeId, RuntimeRepository.STATUS_RUNNING);
        long inDev = task(platformRuntimeId, RuntimeRepository.STATUS_RUNNING);

        worker.recoverInterrupted(platformRuntimeId);

        assertThat(row(inRegression).status()).isEqualTo(RuntimeRepository.STATUS_FAILED);
        assertThat(row(inRegression).failureReason()).isEqualTo(HiSiPlatformWorker.RESTART_INTERRUPTED);
        assertThat(row(inDev).status()).isEqualTo(RuntimeRepository.STATUS_FAILED);
        // 终态之后取消不再被当成「已受理」
        assertThat(protocolService.requestCancel(inRegression)).isFalse();
    }

    @Test
    @DisplayName("成员本机运行时的任务不在这里动（走离线宽限期那套逻辑）；已成功的任务不回退")
    void leavesOtherRuntimesAndTerminalTasksAlone() {
        long onMemberMachine = task(memberRuntimeId, RuntimeRepository.STATUS_RUNNING);
        long delivered = task(platformRuntimeId, RuntimeRepository.STATUS_SUCCEEDED);

        worker.recoverInterrupted(platformRuntimeId);

        assertThat(row(onMemberMachine).status()).isEqualTo(RuntimeRepository.STATUS_RUNNING);
        assertThat(row(onMemberMachine).failureReason()).isNull();
        assertThat(row(delivered).status()).isEqualTo(RuntimeRepository.STATUS_SUCCEEDED);
    }
}
