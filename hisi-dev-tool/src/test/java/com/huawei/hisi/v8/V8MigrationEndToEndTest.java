package com.huawei.hisi.v8;

import com.huawei.hisi.config.SQLiteSchemaInitializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.Result;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.internal.InProcessNeo4jBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * v8 初始化脚本端到端：源 SQLite + 源 Neo4j → 空目标 SQLite + 空目标 Neo4j，
 * 全量复制并在两边把物理路径重写为 project_id / repo_id 映射。
 */
@DisplayName("v8 数据初始化脚本（SQLite + Neo4j 全量复制与路径→ID 重写）")
class V8MigrationEndToEndTest {

    @TempDir
    Path dir;

    private Neo4j srcHarness;
    private Neo4j dstHarness;
    private Driver srcDriver;
    private Driver dstDriver;

    @AfterEach
    void tearDown() {
        V8Identity.reset();
        if (srcDriver != null) {
            try { srcDriver.close(); } catch (Exception ignored) { }
        }
        if (dstDriver != null) {
            try { dstDriver.close(); } catch (Exception ignored) { }
        }
        if (srcHarness != null) {
            try { srcHarness.close(); } catch (Exception ignored) { }
        }
        if (dstHarness != null) {
            try { dstHarness.close(); } catch (Exception ignored) { }
        }
    }

    @Test
    void migratesSqliteAndGraphEndToEnd() throws Exception {
        String knownRoot = "D:/proj/alpha";
        String knownRootBackslashLower = "d:\\proj\\alpha";
        String graphOnly = "E:/graphs/beta-service";
        String unknownSqlitePath = "F:/legacy/legacy-app";

        // ── 源 SQLite ─────────────────────────────────────────────
        Path srcSqlite = dir.resolve("src-devtool.db");
        Path dstSqlite = dir.resolve("dst-devtool.db");
        SingleConnectionDataSource ds = new SingleConnectionDataSource(
                "jdbc:sqlite:" + srcSqlite.toString().replace('\\', '/'), true);
        try {
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            new SQLiteSchemaInitializer(jdbc, new BCryptPasswordEncoder(), "test-pass").initialize();
            jdbc.execute("CREATE TABLE workbench_item (id INTEGER PRIMARY KEY AUTOINCREMENT, item_key TEXT UNIQUE NOT NULL, source TEXT NOT NULL, project_path TEXT NOT NULL, title TEXT NOT NULL)");
            jdbc.execute("CREATE TABLE agent_session (id TEXT PRIMARY KEY, project_paths TEXT, status TEXT)");
            jdbc.update("INSERT INTO sys_project (id, name, canonical_root, visibility) VALUES ('p-alpha', 'Alpha', ?, 'PRIVATE')", knownRootBackslashLower);
            jdbc.update("""
                    INSERT INTO sys_project_repository (project_id, repository_key, repository_name, canonical_root, is_primary)
                    VALUES ('p-alpha', 'rk-alpha', 'alpha', ?, 1)
                    """, knownRootBackslashLower);
            jdbc.update("INSERT INTO generation_task (task_type, project_path, status) VALUES ('ENTRY', ?, 'PENDING')", knownRoot);
            jdbc.update("INSERT INTO workbench_item (item_key, source, project_path, title) VALUES ('log:D:/proj/alpha:42', 'log', 'D:/proj/alpha', 'NPE')");
            jdbc.update("INSERT INTO architecture_diagnosis_snapshot (scope, report_json) VALUES ('D:/proj/alpha', '{\"projectPaths\":[\"D:/proj/alpha\"]}')");
            jdbc.update("INSERT INTO agent_session (id, project_paths, status) VALUES ('s1', '[\"D:/proj/alpha\"]', 'RUNNING')");
            jdbc.update("INSERT INTO glossary_term (project_path, term, synonym) VALUES (?, '订单', 'order')", unknownSqlitePath);
        } finally {
            ds.destroy();
        }
        String sourceSqliteShaBefore = sha256(srcSqlite);

        // ── 源/目标 Neo4j（进程内 Bolt） ───────────────────────────
        srcHarness = new InProcessNeo4jBuilder(dir.resolve("neo4j-src")).withDisabledServer().build();
        dstHarness = new InProcessNeo4jBuilder(dir.resolve("neo4j-dst")).withDisabledServer().build();
        srcDriver = GraphDatabase.driver(srcHarness.boltURI(), AuthTokens.none());
        dstDriver = GraphDatabase.driver(dstHarness.boltURI(), AuthTokens.none());
        String srcUri = srcHarness.boltURI().toString();
        String dstUri = dstHarness.boltURI().toString();

        String methodNodeId = knownRoot + ":com.Foo.bar.abc123";
        String classFile = knownRoot + "/src/main/java/com/Foo.java";
        try (Session s = srcDriver.session(SessionConfig.forDatabase("neo4j"))) {
            s.run("CREATE (m:Method {nodeId: $mid, projectPath: $p, filePath: $fp, className: 'com.Foo', methodName: 'bar', descriptionEmbedding: [0.1, 0.2, 0.3]})",
                    Map.of("mid", methodNodeId, "p", knownRoot, "fp", classFile)).consume();
            s.run("CREATE (c:Class {classId: $cid, projectPath: $p, filePath: $fp, className: 'com.Foo'})",
                    Map.of("cid", knownRoot + ":com.Foo", "p", knownRoot, "fp", classFile)).consume();
            s.run("CREATE (e:EntryPoint {entryId: $eid, projectPath: $p, methodNodeId: $mid, entryKey: 'GET /foo'})",
                    Map.of("eid", knownRoot + ":GET:/foo", "p", knownRoot, "mid", methodNodeId)).consume();
            s.run("CREATE (g:Method {nodeId: $mid, projectPath: $p, filePath: $fp, className: 'com.Gamma', methodName: 'run'})",
                    Map.of("mid", graphOnly + ":com.Gamma.run.def456", "p", graphOnly, "fp", graphOnly + "/src/Gamma.java")).consume();
            // 裸路径（相对目录名）的节点：ID 前缀要替换，但中间的 target 服务名 user-service 不能被改
            s.run("CREATE (x:Method {nodeId: 'external:FEIGN:user-service:com.Demo', projectPath: 'external', className: 'external.feign', methodName: 'x'})").consume();
            s.run("MATCH (a:Method {nodeId: $a}), (b:Method {nodeId: $b}) CREATE (a)-[:CALLS {projectPath: $p, callLine: 12}]->(b)",
                    Map.of("a", methodNodeId, "b", graphOnly + ":com.Gamma.run.def456", "p", knownRoot)).consume();
        }

        Map<String, Object> report = V8DataInitializer.runLibrary(
                srcSqlite.toString(), dstSqlite.toString(), false, false,
                srcUri, null, null, "neo4j", dstUri, null, null, "neo4j", 100, null);
        assertThat(report.get("success")).isEqualTo(true);
        assertThat(report.get("sourceSqliteUnchanged")).isEqualTo(true);

        // 源 SQLite 文件内容字节级未变（只读连接 + VACUUM INTO 只写目标）
        assertThat(sha256(srcSqlite)).isEqualTo(sourceSqliteShaBefore);
        // 源图谱未被改动：节点/关系数量与原始路径属性原样保留
        try (Session s = srcDriver.session(SessionConfig.forDatabase("neo4j"))) {
            assertThat(s.run("MATCH (n) RETURN count(n) AS c").single().get("c").asLong()).isEqualTo(5);
            assertThat(s.run("MATCH ()-[r]->() RETURN count(r) AS c").single().get("c").asLong()).isEqualTo(1);
            assertThat(s.run("MATCH (m:Method {className: 'com.Foo'}) RETURN m.projectPath AS p, m.nodeId AS id")
                    .single().get("p").asString()).isEqualTo(knownRoot);
            assertThat(s.run("MATCH (m:Method {className: 'com.Foo'}) RETURN m.nodeId AS id")
                    .single().get("id").asString()).isEqualTo(methodNodeId);
        }

        // ── 目标 SQLite 断言 ──────────────────────────────────────
        String alphaRepoId;
        SingleConnectionDataSource dstDs = new SingleConnectionDataSource(
                "jdbc:sqlite:" + dstSqlite.toString().replace('\\', '/'), true);
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dstDs);
            alphaRepoId = jdbc.queryForObject(
                    "SELECT repo_id FROM sys_project_repository WHERE project_id = 'p-alpha'", String.class);
            assertThat(alphaRepoId).startsWith("repo_");
            assertThat(jdbc.queryForObject("SELECT project_path FROM generation_task", String.class))
                    .isEqualTo(alphaRepoId);
            assertThat(jdbc.queryForObject("SELECT item_key FROM workbench_item", String.class))
                    .isEqualTo("log:" + alphaRepoId + ":42");
            assertThat(jdbc.queryForObject("SELECT project_paths FROM agent_session", String.class))
                    .contains(alphaRepoId).doesNotContain("D:/proj/alpha");
            assertThat(jdbc.queryForObject("SELECT scope FROM architecture_diagnosis_snapshot", String.class))
                    .isEqualTo(alphaRepoId);
            // 物理路径事实源保留
            assertThat(jdbc.queryForObject(
                    "SELECT canonical_root FROM sys_project_repository WHERE project_id='p-alpha'", String.class))
                    .isEqualTo(knownRootBackslashLower);
            // 图谱独有路径 + SQLite 独有路径：自动建项目/仓库并写映射
            String betaRepoId = jdbc.queryForObject(
                    "SELECT repo_id FROM sys_project_repository WHERE canonical_root = ?", String.class, graphOnly);
            assertThat(betaRepoId).startsWith("repo_");
            String legacyRepoId = jdbc.queryForObject(
                    "SELECT repo_id FROM sys_project_repository WHERE canonical_root = ?", String.class, unknownSqlitePath);
            assertThat(legacyRepoId).startsWith("repo_");
            assertThat(jdbc.queryForObject("SELECT project_path FROM glossary_term", String.class))
                    .isEqualTo(legacyRepoId);
            assertThat(jdbc.queryForObject(
                    "SELECT COUNT(*) FROM path_id_mapping WHERE old_path = ?", Integer.class, knownRoot)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT v FROM v8_meta WHERE k='identity_mode'", String.class))
                    .isEqualTo("id");
        } finally {
            dstDs.destroy();
        }

        // ── 目标 Neo4j 断言 ──────────────────────────────────────
        try (Session s = dstDriver.session(SessionConfig.forDatabase("neo4j"))) {
            long nodes = s.run("MATCH (n) RETURN count(n) AS c").single().get("c").asLong();
            long rels = s.run("MATCH ()-[r]->() RETURN count(r) AS c").single().get("c").asLong();
            assertThat(nodes).isEqualTo(5);
            assertThat(rels).isEqualTo(1);

            Result m = s.run("MATCH (m:Method {className: 'com.Foo'}) RETURN m.nodeId AS id, m.projectPath AS p, m.filePath AS fp, m.descriptionEmbedding AS emb");
            org.neo4j.driver.Record rec = m.single();
            assertThat(rec.get("p").asString()).isEqualTo(alphaRepoId);
            assertThat(rec.get("id").asString()).isEqualTo(alphaRepoId + ":com.Foo.bar.abc123");
            assertThat(rec.get("fp").asString()).isEqualTo(alphaRepoId + "/src/main/java/com/Foo.java");
            assertThat(rec.get("emb").asList(v -> v.asDouble()))
                    .containsExactly(0.1, 0.2, 0.3);
            String embType = s.run("MATCH (m:Method {className: 'com.Foo'}) RETURN valueType(m.descriptionEmbedding) AS t")
                    .single().get("t").asString();
            assertThat(embType).contains("FLOAT");

            String cid = s.run("MATCH (c:Class) RETURN c.classId AS v").single().get("v").asString();
            assertThat(cid).isEqualTo(alphaRepoId + ":com.Foo");

            Result ep = s.run("MATCH (e:EntryPoint) RETURN e.entryId AS id, e.methodNodeId AS mid");
            org.neo4j.driver.Record er = ep.single();
            assertThat(er.get("id").asString()).isEqualTo(alphaRepoId + ":GET:/foo");
            assertThat(er.get("mid").asString()).isEqualTo(alphaRepoId + ":com.Foo.bar.abc123");

            Result rel = s.run("MATCH (a:Method)-[r:CALLS]->(b:Method) RETURN r.projectPath AS p, b.projectPath AS bp");
            org.neo4j.driver.Record rr = rel.single();
            assertThat(rr.get("p").asString()).isEqualTo(alphaRepoId);
            assertThat(rr.get("bp").asString()).startsWith("repo_");

            // 裸路径（相对目录名）节点的 projectPath / nodeId 前缀被替换成 repoId，中间 target 服务名保持原样
            org.neo4j.driver.Record bare = s.run(
                    "MATCH (x:Method {className: 'external.feign'}) RETURN x.projectPath AS p, x.nodeId AS id").single();
            String bareRepoId = bare.get("p").asString();
            assertThat(bareRepoId).startsWith("repo_");
            assertThat(bare.get("id").asString()).isEqualTo(bareRepoId + ":FEIGN:user-service:com.Demo");

            // 临时标签/属性/索引已清理干净
            long leftover = s.run("MATCH (n) WHERE n._v8_src IS NOT NULL OR '__V8Src' IN labels(n) RETURN count(n) AS c")
                    .single().get("c").asLong();
            assertThat(leftover).isZero();
        }

        // 目标库不空时再次迁移必须被拒绝（不会清空已有数据）
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> V8Neo4jMigrator.copyAll(
                        srcDriver, "neo4j", dstDriver, "neo4j", V8PathRewriter.build(Map.of()), 100))
                .hasMessageContaining("不是空库");
    }

    private static String sha256(Path file) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(file));
        return java.util.HexFormat.of().formatHex(md.digest());
    }
}
