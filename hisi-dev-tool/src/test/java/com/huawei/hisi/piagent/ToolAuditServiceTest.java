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

/**
 * 工具门禁账本：审计落库、审批单（同会话同工具同指纹只建一次）、批准/驳回、批准文件写出。
 * 用真内存 SQLite（团队模块的同一套用法），不 mock JDBC。
 */
@DisplayName("ToolAuditService keeps the audit ledger and approvals")
class ToolAuditServiceTest {

    @TempDir
    Path dir;

    private ToolAuditService service;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE agent_tool_audit (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,"
                + " flow TEXT, tool TEXT NOT NULL, fingerprint TEXT NOT NULL, phase TEXT NOT NULL,"
                + " error INTEGER DEFAULT 0, created_at INTEGER DEFAULT (strftime('%s','now')))");
        jdbc.execute("CREATE TABLE agent_tool_approval (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,"
                + " tool TEXT NOT NULL, fingerprint TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'pending',"
                + " created_at INTEGER DEFAULT (strftime('%s','now')))");
        jdbc.execute("CREATE TABLE agent_file_change (id INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL,"
                + " flow TEXT, path TEXT NOT NULL, before TEXT, after TEXT, added INTEGER DEFAULT 0,"
                + " removed INTEGER DEFAULT 0, created_at INTEGER DEFAULT (strftime('%s','now')))");
        service = new ToolAuditService(jdbc);
    }

    @Test
    @DisplayName("文件改动账导入：按行解析、算增删、导完删账本文件")
    void fileChangesLedgerIsImportedAndRemoved() throws Exception {
        Path sessionDir = Files.createDirectories(dir.resolve("sessions").resolve("s1"));
        Files.writeString(sessionDir.resolve("file-changes.jsonl"),
                "{\"tool\":\"write\",\"path\":\"A.java\",\"before\":\"a\\nb\",\"after\":\"a\\nb\\nc\",\"fp\":\"f1\"}\n"
                        + "{\"tool\":\"write\",\"path\":\"B.java\",\"before\":null,\"after\":\"x\",\"fp\":\"f2\"}\n");

        assertThat(service.importFileChanges(sessionDir, "s1", "workbench-dev")).isEqualTo(2);
        assertThat(Files.exists(sessionDir.resolve("file-changes.jsonl"))).as("导完即删").isFalse();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT path, added, removed FROM agent_file_change ORDER BY id");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("path", "A.java").containsEntry("added", 1).containsEntry("removed", 0);
        assertThat(rows.get(1)).containsEntry("path", "B.java").containsEntry("added", 1);
    }

    @Test
    @DisplayName("按修复运行汇总：只认开发阶段会话前缀 wb-dev-<runId>-")
    void fileChangesForRunMatchesTheDevelopSessionPrefix() throws Exception {
        jdbc.update("INSERT INTO agent_file_change (session_id, flow, path) VALUES ('wb-dev-7-abcd','workbench-dev','X.java')");
        jdbc.update("INSERT INTO agent_file_change (session_id, flow, path) VALUES ('wb-dev-8-efgh','workbench-dev','Y.java')");
        jdbc.update("INSERT INTO agent_file_change (session_id, flow, path) VALUES ('ram-chat-xyz','ram','Z.java')");

        List<Map<String, Object>> rows = service.fileChangesForRun(7, 50);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0)).containsEntry("path", "X.java");
    }

    @Test
    @DisplayName("独立审阅按指纹自动批准：有 pending 改状态，没有直接插 approved")
    void approveByFingerprintFlipsOrInserts() {
        service.handlePendingApproval(Map.of("s", "s1", "tool", "bash", "fp", "f9"), "s1");
        service.approveByFingerprint("s1", "bash", "f9");
        service.approveByFingerprint("s1", "bash", "f-new");

        List<Map<String, Object>> approved = jdbc.queryForList(
                "SELECT tool, fingerprint FROM agent_tool_approval WHERE status='approved'");
        assertThat(approved).hasSize(2);
        assertThat(service.pendingApprovals(10)).isEmpty();
    }

    @Test
    @DisplayName("审计事件逐条落库：调用/结果阶段与出错标志都分开")
    void auditEventsLandAsRows() {
        service.handleAuditEvent("tool_audit", Map.of("s", "s1", "tool", "write", "fp", "f1"), "workbench-dev", "s1");
        service.handleAuditEvent("tool_audit_result", Map.of("s", "s1", "tool", "write", "fp", "f1", "err", 1), "workbench-dev", "s1");

        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT session_id, flow, tool, phase, error FROM agent_tool_audit ORDER BY id");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("phase", "call").containsEntry("error", 0);
        assertThat(rows.get(1)).containsEntry("phase", "result").containsEntry("error", 1);
    }

    @Test
    @DisplayName("审批单：同会话同工具同指纹只建一次；批准与驳回各改各的状态")
    void approvalsAreDeduplicatedAndDecidable() {
        service.handlePendingApproval(Map.of("s", "s1", "tool", "bash", "fp", "f9"), "s1");
        service.handlePendingApproval(Map.of("s", "s1", "tool", "bash", "fp", "f9"), "s1");
        service.handlePendingApproval(Map.of("s", "s1", "tool", "bash", "fp", "f10"), "s1");

        List<Map<String, Object>> pending = service.pendingApprovals(10);
        assertThat(pending).hasSize(2);

        long first = ((Number) pending.get(0).get("id")).longValue();
        assertThat(service.decide(first, true)).isTrue();
        assertThat(service.decide(first, true)).as("已处理的不再改").isFalse();
        assertThat(service.pendingApprovals(10)).hasSize(1);
    }

    @Test
    @DisplayName("批准文件：只带已批准的工具+指纹；没批过的会话写出来是空清单")
    void approvalsFileCarriesOnlyApprovedPairs() throws Exception {
        service.handlePendingApproval(Map.of("s", "s1", "tool", "write", "fp", "fa"), "s1");
        service.handlePendingApproval(Map.of("s", "s1", "tool", "write", "fp", "fb"), "s1");
        List<Map<String, Object>> pending = service.pendingApprovals(10);
        for (Map<String, Object> row : pending) {
            service.decide(((Number) row.get("id")).longValue(), "fa".equals(row.get("fingerprint")));
        }

        Path sessionDir = dir.resolve("sessions").resolve("s1");
        service.writeApprovalsFile(sessionDir, "s1");
        String text = Files.readString(sessionDir.resolve("approvals.json"));
        assertThat(text).contains("\"approved\"").contains("fa").doesNotContain("fb");

        Path other = dir.resolve("sessions").resolve("s2");
        service.writeApprovalsFile(other, "s2");
        assertThat(Files.readString(other.resolve("approvals.json"))).contains("\"approved\":[]");
    }
}
