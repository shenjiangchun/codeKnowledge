package com.huawei.hisi.piagent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 计划账：版本化提交、步骤/验收标准附到最近一份、审批状态机、最新已批准全文、计划文件落盘。
 */
@DisplayName("PlanStore keeps versioned plans and approvals")
class PlanStoreTest {

    @TempDir
    Path dir;

    private PlanStore store;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE agent_plan (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,"
                + " flow TEXT, version INTEGER NOT NULL, plan_md TEXT, steps_json TEXT, goal_json TEXT,"
                + " status TEXT NOT NULL DEFAULT 'pending', reject_reason TEXT,"
                + " created_at INTEGER DEFAULT (strftime('%s','now')))");
        PiAgentInstaller installer = mock(PiAgentInstaller.class);
        when(installer.agentDir()).thenReturn(dir);
        store = new PlanStore(jdbc, installer);
    }

    @Test
    @DisplayName("提交计划：版本递增、落待审单、写版本化 PLAN.md；审批状态机（驳回带理由）")
    void plansAreVersionedAndDecidable() throws Exception {
        Map<String, Object> first = store.submit("s1", "workbench-dev", "# 方案一\n改 A");
        Map<String, Object> second = store.submit("s1", "workbench-dev", "# 方案二\n改 B");

        assertThat(first).containsEntry("version", 1).containsEntry("status", "pending");
        assertThat(second).containsEntry("version", 2);
        assertThat(Files.readString(dir.resolve("plans").resolve("s1-v2.md"))).contains("方案二");

        List<Map<String, Object>> pending = store.pending(10);
        assertThat(pending).hasSize(2);
        long id = ((Number) pending.get(0).get("id")).longValue();
        assertThat(store.decide(id, true, null)).isTrue();
        assertThat(store.decide(id, true, null)).isFalse().as("已处理的不再改");
        assertThat(store.latestApproved("s1")).contains("方案二");

        long other = ((Number) store.pending(10).get(0).get("id")).longValue();
        assertThat(store.decide(other, false, "范围不对")).isTrue();
        assertThat(String.valueOf(store.pending(10))).doesNotContain("方案一");
    }

    @Test
    @DisplayName("步骤与验收标准附到最近一份计划；没提交过计划时返回 false")
    void stepsAndGoalAttachToTheLatestPlan() {
        store.submit("s1", "workbench-dev", "方案");
        assertThat(store.updateSteps("s1", "[{\"id\":\"1\",\"title\":\"改 A\"}]")).isTrue();
        assertThat(store.updateGoal("s1", "[{\"criterion\":\"测试过\",\"evidence\":\"mvn test 通过\"}]")).isTrue();

        Map<String, Object> plan = store.pending(10).get(0);
        assertThat(String.valueOf(plan.get("steps_json"))).contains("改 A");
        assertThat(String.valueOf(plan.get("goal_json"))).contains("evidence");

        assertThat(store.updateSteps("s-other", "[]")).isFalse();
    }
}
