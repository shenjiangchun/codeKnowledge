package com.huawei.hisi.v8;

import com.huawei.hisi.config.SQLiteSchemaInitializer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("v8 身份模型：SQLite 路径迁移与文本重写")
class V8SqliteMigratorTest {

    @TempDir
    Path dir;

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        V8Identity.reset();
        ds = new SingleConnectionDataSource("jdbc:sqlite:" + dir.resolve("mig.db").toString().replace('\\', '/'), true);
        jdbc = new JdbcTemplate(ds);
        new SQLiteSchemaInitializer(jdbc, new BCryptPasswordEncoder(), "test-pass").initialize();
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS workbench_item (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    item_key TEXT UNIQUE NOT NULL,
                    source TEXT NOT NULL,
                    project_path TEXT NOT NULL,
                    title TEXT NOT NULL
                )
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agent_session (
                    id TEXT PRIMARY KEY,
                    project_paths TEXT,
                    status TEXT
                )
                """);
    }

    @AfterEach
    void tearDown() {
        V8Identity.reset();
        if (ds != null) {
            ds.destroy();
        }
    }

    @Test
    void migratesKnownRepoAndAutoCreatesUnknownGraphPath() {
        String knownRoot = "D:/proj/alpha";
        String knownRootBackslashLower = "d:\\proj\\alpha";
        jdbc.update("INSERT INTO sys_project (id, name, canonical_root, visibility) VALUES (?, ?, ?, 'PRIVATE')",
                "p-alpha", "Alpha", knownRootBackslashLower);
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repository_key, repository_name, canonical_root, is_primary)
                VALUES ('p-alpha', 'rk-alpha', 'alpha', ?, 1)
                """, knownRootBackslashLower);
        // 同一物理仓库可被多个团队项目绑定：两行共享同一个确定性 repo_id（不能因唯一约束留空）
        jdbc.update("INSERT INTO sys_project (id, name, canonical_root, visibility) VALUES ('p-alpha2', 'Alpha Copy', ?, 'PRIVATE')", knownRootBackslashLower);
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repository_key, repository_name, canonical_root, is_primary)
                VALUES ('p-alpha2', 'rk-alpha', 'alpha', ?, 1)
                """, knownRootBackslashLower);
        jdbc.update("""
                INSERT INTO generation_task (task_type, project_path, status) VALUES ('ENTRY', ?, 'PENDING')
                """, knownRoot);
        // 全局配置（PROJECT_DIR 扫描根）是物理路径，不能被改写成 ID
        jdbc.update("INSERT OR REPLACE INTO app_config (key, value) VALUES ('PROJECT_DIR', ?)", knownRoot);
        jdbc.update("""
                INSERT INTO workbench_item (item_key, source, project_path, title)
                VALUES ('log:D:/proj/alpha:42', 'log', 'D:/proj/alpha', 'NPE')
                """);
        jdbc.update("""
                INSERT INTO architecture_diagnosis_snapshot (scope, report_json)
                VALUES ('D:/proj/alpha', '{"projectPaths":["D:/proj/alpha"]}')
                """);
        jdbc.update("""
                INSERT INTO project_group (app_id, app_name, project_paths) VALUES ('g1', 'G', '["D:/proj/alpha"]')
                """);
        jdbc.update("""
                INSERT INTO agent_session (id, project_paths, status) VALUES ('s1', '["D:/proj/alpha"]', 'RUNNING')
                """);
        String graphOnly = "E:/graphs/beta-service";

        V8SqliteMigrator.SqliteMigrationStats stats = V8SqliteMigrator.migrate(jdbc, List.of(graphOnly), s -> { });

        assertThat(stats.identityMode()).isEqualTo("id");
        assertThat(stats.autoRepositories()).isEqualTo(1);
        assertThat(stats.autoProjects()).isEqualTo(1);

        // 已知仓库 repo_id 稳定且写回路径键表
        Map<String, Object> repo = jdbc.queryForMap(
                "SELECT repo_id, project_id FROM sys_project_repository WHERE project_id = 'p-alpha'");
        String alphaRepoId = String.valueOf(repo.get("repo_id"));
        assertThat(alphaRepoId).startsWith("repo_");
        assertThat(jdbc.queryForObject(
                "SELECT repo_id FROM sys_project_repository WHERE project_id = 'p-alpha2'", String.class))
                .isEqualTo(alphaRepoId);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_project_repository WHERE repo_id IS NULL OR TRIM(repo_id) = ''", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT project_path FROM generation_task", String.class))
                .isEqualTo(alphaRepoId);
        Map<String, Object> task = jdbc.queryForMap(
                "SELECT repo_id, project_id FROM generation_task WHERE project_path = ?", alphaRepoId);
        assertThat(task.get("repo_id")).isEqualTo(alphaRepoId);
        assertThat(task.get("project_id")).isEqualTo("p-alpha");

        // item_key / report_json / project_group / agent_session 内嵌路径全部重写
        assertThat(jdbc.queryForObject("SELECT item_key FROM workbench_item", String.class))
                .isEqualTo("log:" + alphaRepoId + ":42");
        String reportJson = jdbc.queryForObject("SELECT report_json FROM architecture_diagnosis_snapshot", String.class);
        assertThat(reportJson).contains("\"" + alphaRepoId + "\"").doesNotContain("D:/proj/alpha");
        assertThat(jdbc.queryForObject("SELECT scope FROM architecture_diagnosis_snapshot", String.class))
                .isEqualTo(alphaRepoId);
        assertThat(jdbc.queryForObject("SELECT repo_id FROM architecture_diagnosis_snapshot", String.class))
                .isEqualTo(alphaRepoId);
        // project_group 是团队仓库同步/前端分组配置的物理路径事实源，保持原样（不重写为 ID）
        assertThat(jdbc.queryForObject("SELECT project_paths FROM project_group", String.class))
                .isEqualTo("[\"D:/proj/alpha\"]");
        assertThat(jdbc.queryForObject("SELECT value FROM app_config WHERE key='PROJECT_DIR'", String.class))
                .isEqualTo(knownRoot);
        assertThat(jdbc.queryForObject("SELECT project_paths FROM agent_session", String.class))
                .contains(alphaRepoId).doesNotContain("D:/proj/alpha");

        // 物理路径事实源保持不动
        assertThat(jdbc.queryForObject("SELECT canonical_root FROM sys_project_repository WHERE project_id='p-alpha'",
                String.class)).isEqualTo(knownRootBackslashLower);
        assertThat(jdbc.queryForObject("SELECT canonical_root FROM sys_project WHERE id='p-alpha'", String.class))
                .isEqualTo(knownRootBackslashLower);

        // 图谱独有的旧路径自动建项目 + 仓库并写映射
        Map<String, Object> autoRepo = jdbc.queryForMap("""
                SELECT r.repo_id, r.project_id, r.canonical_root, p.project_key, p.name
                FROM sys_project_repository r JOIN sys_project p ON p.id = r.project_id
                WHERE r.canonical_root = ?
                """, graphOnly);
        assertThat(String.valueOf(autoRepo.get("repo_id"))).startsWith("repo_");
        assertThat(autoRepo.get("project_key")).isNotNull();
        assertThat(String.valueOf(autoRepo.get("name"))).isEqualTo("beta-service");
        Integer mapCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM path_id_mapping WHERE old_path = ?", Integer.class, graphOnly);
        assertThat(mapCount).isEqualTo(1);

        // 注册表进入 id 模式：repo_id 可解析为物理目录
        assertThat(V8Identity.isIdMode()).isTrue();
        assertThat(V8Identity.scopeKeyOfPath(knownRoot)).isEqualTo(alphaRepoId);
        assertThat(V8Identity.fsPath(alphaRepoId)).isEqualToIgnoringCase(knownRoot);
        assertThat(V8Identity.resolveSingleScope("D:/proj/alpha")).isEqualTo(alphaRepoId);

        // 重复执行幂等：不再新建仓库/项目，映射不膨胀
        V8SqliteMigrator.SqliteMigrationStats again = V8SqliteMigrator.migrate(jdbc, List.of(graphOnly), s -> { });
        assertThat(again.autoProjects()).isZero();
        assertThat(again.autoRepositories()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_project_repository WHERE project_id='p-alpha'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void rejectsSourceTargetSameDatabaseOrSameNeo4j() throws Exception {
        assertThat(V8DataInitializer.sameNeo4jTarget("bolt://127.0.0.1:7687/", "neo4j",
                "bolt://127.0.0.1:7687", " neo4j ")).isTrue();
        assertThat(V8DataInitializer.sameNeo4jTarget("bolt://127.0.0.1:7687", "neo4j",
                "bolt://127.0.0.1:7688", "neo4j")).isFalse();
        assertThat(V8DataInitializer.sameNeo4jTarget("bolt://127.0.0.1:7687", "neo4j",
                "bolt://127.0.0.1:7687", "v8")).isFalse();

        Path same = dir.resolve("same.db");
        java.nio.file.Files.writeString(same, "placeholder");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        V8DataInitializer.runLibrary(same.toString(), same.toString().toUpperCase(),
                                true, true, null, null, null, null, null, null, null, null, 100, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能是同一个文件");
        // 源文件未被删除/覆盖
        assertThat(java.nio.file.Files.readString(same)).isEqualTo("placeholder");
    }

    @Test
    void bareRelativePathMapsOnlyStructuredValuesNotNamesOrFreeText() {
        jdbc.update("INSERT INTO sys_project (id, name, canonical_root, visibility) VALUES ('p-us', 'user-service', 'D:/x/user-service', 'PRIVATE')");
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repository_key, repository_name, canonical_root, is_primary)
                VALUES ('p-us', 'rk-us', 'user-service', 'D:/x/user-service', 1)
                """);
        jdbc.update("INSERT INTO generation_task (task_type, project_path, status) VALUES ('ENTRY', 'user-service', 'PENDING')");
        jdbc.update("INSERT INTO workbench_item (item_key, source, project_path, title) VALUES ('log:user-service:42', 'log', 'user-service', 'NPE in user-service')");

        V8SqliteMigrator.SqliteMigrationStats stats = V8SqliteMigrator.migrate(jdbc, List.of(), s -> { });

        String bareRepoId = jdbc.queryForObject("SELECT repo_id FROM path_id_mapping WHERE old_path = 'user-service'", String.class);
        assertThat(bareRepoId).startsWith("repo_");
        // 结构化路径列 / item_key 精确映射到 bare 路径自己的 repoId
        assertThat(jdbc.queryForObject("SELECT project_path FROM generation_task", String.class)).isEqualTo(bareRepoId);
        assertThat(jdbc.queryForObject("SELECT item_key FROM workbench_item", String.class))
                .isEqualTo("log:" + bareRepoId + ":42");
        // 项目名 / 仓库名 / 普通文案保持原样（不能被裸目录名子串替换）
        assertThat(jdbc.queryForObject("SELECT name FROM sys_project WHERE id='p-us'", String.class)).isEqualTo("user-service");
        assertThat(jdbc.queryForObject("SELECT project_key FROM sys_project WHERE id='p-us'", String.class)).isEqualTo("user-service");
        assertThat(jdbc.queryForObject("SELECT repository_name FROM sys_project_repository WHERE project_id='p-us'", String.class))
                .isEqualTo("user-service");
        assertThat(jdbc.queryForObject("SELECT title FROM workbench_item", String.class)).isEqualTo("NPE in user-service");
        assertThat(jdbc.queryForObject("SELECT canonical_root FROM sys_project WHERE id='p-us'", String.class))
                .isEqualTo("D:/x/user-service");
        // 数据质量告警写入 stats（非绝对路径 / 目录不存在），不阻断迁移
        org.assertj.core.api.Assertions.assertThat(stats.warnings())
                .anyMatch(w -> w.contains("不是绝对路径") && w.contains("user-service"));
    }

    @Test
    void rewritesPathVariantsAndLists() {
        V8PathRewriter.Rules rules = V8PathRewriter.build(Map.of(
                "C:\\Users\\dev\\proj", "repo_abc123",
                "C:/Users/dev/proj", "repo_abc123",
                "external", "repo_ext",
                "C:/proj/user-service", "repo_yyy"));
        assertThat(rules.rewrite("C:\\Users\\dev\\proj:com.Foo")).isEqualTo("repo_abc123:com.Foo");
        assertThat(rules.rewrite("C:/Users/dev/proj/src/Main.java")).isEqualTo("repo_abc123/src/Main.java");
        assertThat(rules.rewrite("c:/users/dev/proj/src/Main.java")).isEqualTo("repo_abc123/src/Main.java");
        assertThat(rules.rewrite("no path here")).isEqualTo("no path here");
        // JSON 文本里反斜杠被转义成两个也要能认出来
        assertThat(rules.rewrite("{\"p\":\"C:\\\\Users\\\\dev\\\\proj\\\\src\"}"))
                .contains("repo_abc123").doesNotContain("Users");
        assertThat(rules.rewriteProperty(List.of("C:/Users/dev/proj:a", "plain")))
                .isEqualTo(List.of("repo_abc123:a", "plain"));
        // 裸路径（相对目录名）：自由文本不做子串替换；结构化值/ID 前缀精确替换
        V8PathRewriter.Rules withBare = V8PathRewriter.build(Map.of(
                "external", "repo_ext", "user-service", "repo_us", "C:/proj/user-service", "repo_yyy"));
        assertThat(withBare.rewrite("project user-service name")).isEqualTo("project user-service name");
        assertThat(withBare.rewriteStructuredScope("user-service")).isEqualTo("repo_us");
        assertThat(withBare.rewriteStructuredScope("user-service,C:/proj/user-service"))
                .isEqualTo("repo_us,repo_yyy");
        assertThat(withBare.rewriteItemKey("log:user-service:42")).isEqualTo("log:repo_us:42");
        assertThat(withBare.rewriteItemKey("log:C:/proj/user-service:42")).isEqualTo("log:repo_yyy:42");
        assertThat(withBare.rewriteLeading("user-service:com.Foo")).isEqualTo("repo_us:com.Foo");
        assertThat(withBare.rewriteLeading("C:/proj/user-service/src/A.java")).isEqualTo("repo_yyy/src/A.java");
        // 只替换开头的项目前缀，中间同名目标服务名（external:FEIGN:user-service:...）不能被改
        assertThat(withBare.rewriteLeading("external:FEIGN:user-service:com.Foo"))
                .isEqualTo("repo_ext:FEIGN:user-service:com.Foo");
    }
}
