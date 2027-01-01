package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SQLiteSchemaInitializer;
import com.huawei.hisi.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * hiapm 多仓聚合项目组建团队方案（2026-12-22）的验收测试：T01–T12。
 * 真内存 SQLite（团队模块同一套用法）；聚合同步的夹具用 @TempDir 里的真实 Git 目录。
 */
@DisplayName("TeamProjectRepositoryService 多仓团队关系")
class TeamProjectRepositoryServiceTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private TeamProjectRepositoryService service;
    private ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("PRAGMA foreign_keys = ON");
        for (String ddl : List.of(
                """
                CREATE TABLE sys_project (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, codehub_url TEXT, canonical_root TEXT,
                    git_branch_default TEXT DEFAULT 'master', created_by TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')),
                    visibility TEXT NOT NULL DEFAULT 'PRIVATE')
                """,
                """
                CREATE TABLE sys_project_repository (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL,
                    repository_key TEXT NOT NULL, repository_name TEXT NOT NULL, codehub_url TEXT,
                    canonical_root TEXT NOT NULL, git_branch_default TEXT NOT NULL DEFAULT 'master',
                    is_primary INTEGER NOT NULL DEFAULT 0 CHECK (is_primary IN (0, 1)),
                    source_group_app_id TEXT, repo_id TEXT,
                    created_at INTEGER NOT NULL DEFAULT (strftime('%s','now')),
                    updated_at INTEGER NOT NULL DEFAULT (strftime('%s','now')),
                    UNIQUE (project_id, repository_key),
                    FOREIGN KEY (project_id) REFERENCES sys_project(id) ON DELETE CASCADE)
                """,
                """
                CREATE TABLE project_group (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, app_id TEXT NOT NULL, app_name TEXT,
                    project_paths TEXT NOT NULL, description TEXT,
                    created_at INTEGER DEFAULT (strftime('%s','now')), updated_at INTEGER DEFAULT (strftime('%s','now')))
                """,
                """
                CREATE TABLE remote_project (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, git_url TEXT NOT NULL,
                    username TEXT, encrypted_password TEXT, branch TEXT DEFAULT 'main', local_path TEXT,
                    clone_status TEXT DEFAULT 'PENDING', last_sync_at INTEGER,
                    created_at INTEGER DEFAULT (strftime('%s','now')))
                """)) {
            jdbc.execute(ddl);
        }
        service = new TeamProjectRepositoryService(jdbc, new ProjectRepository(jdbc),
                new DataSourceTransactionManager(ds));
    }

    private Path gitRepo(String name) throws Exception {
        Path repo = Files.createDirectories(dir.resolve(name));
        Files.createDirectories(repo.resolve(".git"));
        return repo;
    }

    private void project(String id, String name, String root) {
        jdbc.update("INSERT INTO sys_project (id, name, canonical_root, git_branch_default) VALUES (?,?,?,?)",
                id, name, root, "master");
    }

    private int bindings(String projectId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project_repository WHERE project_id = ?",
                Integer.class, projectId);
        return n == null ? 0 : n;
    }

    @Test
    @DisplayName("T01 老项目只有 canonical_root：查询合成一条兼容主仓（不写库）")
    void legacyProjectSynthesizesACompatRepository() {
        project("p-legacy", "老项目", "C:/x/old-repo");

        List<TeamProjectRepositoryService.Binding> rows = service.listRepositories("p-legacy");

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).primary()).isTrue();
        assertThat(rows.get(0).canonicalRoot()).isEqualTo(TeamProjectRepositoryService.normalizeRoot("C:/x/old-repo"));
        assertThat(bindings("p-legacy")).isZero();
    }

    @Test
    @DisplayName("T02 新建团队不绑定仓库：列表为空、主仓为 null")
    void aNewTeamWithoutRepositoriesIsEmpty() {
        project("p-new", "新团队", null);

        assertThat(service.listRepositories("p-new")).isEmpty();
        assertThat(service.resolvePrimaryRoot("p-new")).isNull();
        assertThat(service.resolveProjectPaths("p-new")).isEmpty();
    }

    @Test
    @DisplayName("T03 手工关联仓库：重复添加不产生重复行；非 Git 目录拒绝")
    void manualBindIsDeduplicatedAndValidated() throws Exception {
        project("p1", "团队一", null);
        Path repo = gitRepo("repo-a");

        assertThat(service.bind("p1", "仓库A", repo.toString(), null, "main", false))
                .containsEntry("success", true);
        assertThat(service.bind("p1", "仓库A改", repo.toString(), "http://git/x.git", "dev", false))
                .containsEntry("success", true);
        assertThat(bindings("p1")).isEqualTo(1);

        assertThat(service.bind("p1", "假目录", dir.resolve("not-a-repo").toString(), null, null, false))
                .containsEntry("success", false);
    }

    @Test
    @DisplayName("T04 设主仓：同项目仅一条主仓，旧字段同一事务回写")
    void setPrimaryWritesBackLegacyFields() throws Exception {
        project("p1", "团队一", null);
        Path a = gitRepo("repo-a");
        Path b = gitRepo("repo-b");
        service.bind("p1", "A", a.toString(), null, "master", true);
        service.bind("p1", "B", b.toString(), null, "dev", false);

        assertThat(service.setPrimary("p1", TeamProjectRepositoryService.repositoryKeyOf(
                TeamProjectRepositoryService.normalizeRoot(b.toString())))).containsEntry("success", true);

        List<TeamProjectRepositoryService.Binding> rows = service.listRepositories("p1");
        assertThat(rows.stream().filter(TeamProjectRepositoryService.Binding::primary)).hasSize(1);
        assertThat(rows.stream().filter(TeamProjectRepositoryService.Binding::primary).findFirst().orElseThrow()
                .repositoryName()).isEqualTo("B");
        Map<String, Object> legacy = jdbc.queryForMap("SELECT canonical_root, git_branch_default FROM sys_project WHERE id = 'p1'");
        assertThat(String.valueOf(legacy.get("canonical_root")))
                .isEqualTo(TeamProjectRepositoryService.normalizeRoot(b.toString()));
        assertThat(String.valueOf(legacy.get("git_branch_default"))).isEqualTo("dev");
    }

    @Test
    @DisplayName("T05/T06 聚合项目同步：一次 53 仓语义（夹具 3 仓）新增，重复同步幂等")
    void syncFromGroupIsIdempotent() throws Exception {
        project("p1", "团队一", null);
        Path a = gitRepo("repo-a");
        Path b = gitRepo("repo-b");
        Path c = gitRepo("repo-c");
        jdbc.update("INSERT INTO project_group (app_id, app_name, project_paths) VALUES (?,?,?)",
                "hiapm", "聚合", mapper.writeValueAsString(List.of(a.toString(), b.toString(), c.toString())));

        TeamProjectRepositoryService.SyncOutcome first = service.syncFromGroup("p1", "hiapm", false);
        assertThat(first.added()).isEqualTo(3);
        assertThat(first.warnings()).isEmpty();
        assertThat(bindings("p1")).isEqualTo(3);

        TeamProjectRepositoryService.SyncOutcome second = service.syncFromGroup("p1", "hiapm", false);
        assertThat(second.added()).isZero();
        assertThat(second.removed()).isZero();
        assertThat(bindings("p1")).isEqualTo(3);
        assertThat(service.listRepositories("p1").stream()
                .filter(r -> "hiapm".equals(r.sourceGroupAppId()))).hasSize(3);
    }

    @Test
    @DisplayName("T07/T08 MERGE 遇缺失路径保留已有并警告；removeMissing 只解除来源已消失的")
    void syncWarnsOnMissingPathsAndRemovesOnlyWhenAsked() throws Exception {
        project("p1", "团队一", null);
        Path a = gitRepo("repo-a");
        Path gone = dir.resolve("repo-gone");
        jdbc.update("INSERT INTO project_group (app_id, project_paths) VALUES ('g', ?)",
                mapper.writeValueAsString(List.of(a.toString(), gone.toString())));
        service.syncFromGroup("p1", "g", false);
        assertThat(bindings("p1")).isEqualTo(1);
        assertThat(service.listRepositories("p1").get(0).sourceGroupAppId()).isEqualTo("g");

        jdbc.update("UPDATE project_group SET project_paths = ? WHERE app_id = 'g'",
                mapper.writeValueAsString(List.of()));
        TeamProjectRepositoryService.SyncOutcome merged = service.syncFromGroup("p1", "g", false);
        assertThat(merged.removed()).isZero();
        assertThat(bindings("p1")).isEqualTo(1);

        TeamProjectRepositoryService.SyncOutcome pruned = service.syncFromGroup("p1", "g", true);
        assertThat(pruned.removed()).isEqualTo(1);
        assertThat(bindings("p1")).isZero();
    }

    @Test
    @DisplayName("T10 多仓无主仓：任务侧必须显式指定仓库")
    void multiRepoWithoutPrimaryRequiresExplicitChoice() throws Exception {
        project("p1", "团队一", null);
        assertThat(service.requiresExplicitRepository("p1")).isFalse();

        Path a = gitRepo("repo-a");
        Path b = gitRepo("repo-b");
        service.bind("p1", "A", a.toString(), null, "master", false);
        service.bind("p1", "B", b.toString(), null, "master", false);
        assertThat(service.requiresExplicitRepository("p1")).isTrue();

        service.setPrimary("p1", TeamProjectRepositoryService.repositoryKeyOf(
                TeamProjectRepositoryService.normalizeRoot(a.toString())));
        assertThat(service.requiresExplicitRepository("p1")).isFalse();
    }

    @Test
    @DisplayName("T11 删除团队：关系级联清理（外键 ON），本地仓库不受影响")
    void deletingAProjectCascadesBindings() throws Exception {
        project("p1", "团队一", null);
        Path a = gitRepo("repo-a");
        service.bind("p1", "A", a.toString(), null, "master", true);
        jdbc.update("DELETE FROM sys_project WHERE id = 'p1'");

        assertThat(bindings("p1")).isZero();
        assertThat(Files.isDirectory(a)).isTrue();
    }

    @Test
    @DisplayName("T12 启动迁移幂等：重复 initialize 不产生重复兼容记录；主仓解除前需另设")
    void startupMigrationIsIdempotent() throws Exception {
        // 用真实 SQLiteSchemaInitializer 跑全量 DDL + 迁移（in-memory），连跑两次
        SQLiteSchemaInitializer initializer = new SQLiteSchemaInitializer(jdbc,
                new BCryptPasswordEncoder(), "ignored");
        initializer.initialize();
        initializer.initialize();

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_project_repository", Integer.class);
        assertThat(count).isNotNull();
        // 全量 schema 下可能已有其它数据，只验证迁移本身：给一个旧项目手工造数据再跑一遍初始化
        project("p-legacy-2", "旧项目2", "C:/x/old-repo-2");
        initializer.initialize();
        initializer.initialize();
        assertThat(bindings("p-legacy-2")).isEqualTo(1);
    }

    @Test
    @DisplayName("解除主仓前必须先另设主仓（或显式允许无主仓）")
    void unbindingThePrimaryNeedsAnotherPrimaryOrExplicitConsent() throws Exception {
        project("p1", "团队一", null);
        Path a = gitRepo("repo-a");
        service.bind("p1", "A", a.toString(), null, "master", true);
        String key = TeamProjectRepositoryService.repositoryKeyOf(TeamProjectRepositoryService.normalizeRoot(a.toString()));

        assertThat(service.unbind("p1", key, false)).containsEntry("success", false);
        assertThat(service.unbind("p1", key, true)).containsEntry("success", true);
        assertThat(bindings("p1")).isZero();
    }
}
