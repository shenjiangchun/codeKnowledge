package com.huawei.hisi.v8;

import com.huawei.hisi.knowledgegraph.util.ProjectPathResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("v8 身份模型：作用域解析、多仓库 token、存储路径映射")
class V8IdentityTest {

    private SingleConnectionDataSource ds;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        V8Identity.reset();
        ds = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE sys_project (id TEXT PRIMARY KEY, name TEXT, project_key TEXT, canonical_root TEXT)");
        jdbc.execute("""
                CREATE TABLE sys_project_repository (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT, repo_id TEXT, repository_key TEXT,
                    repository_name TEXT, canonical_root TEXT, git_branch_default TEXT, is_primary INTEGER)
                """);
        jdbc.execute("CREATE TABLE v8_meta (k TEXT PRIMARY KEY, v TEXT)");
        jdbc.execute("CREATE TABLE path_id_mapping (old_path TEXT PRIMARY KEY, normalized_path TEXT, project_id TEXT, repo_id TEXT)");
        jdbc.update("INSERT INTO sys_project (id, name, project_key, canonical_root) VALUES ('p1', '团队项目', 'team-one', 'D:/proj/alpha')");
        jdbc.update("INSERT INTO sys_project (id, name, project_key, canonical_root) VALUES ('p2', 'Beta', 'beta', 'E:/proj/beta')");
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p1', 'repo_aaa', 'rk1', 'alpha-web', 'd:/proj/alpha', 'master', 1)
                """);
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p1', 'repo_bbb', 'rk2', 'alpha-server', 'd:/proj/alpha-server', 'main', 0)
                """);
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p2', 'repo_ccc', 'rk3', 'beta', 'e:/proj/beta', 'master', 1)
                """);
        jdbc.update("INSERT INTO v8_meta (k, v) VALUES ('identity_mode', 'id')");
        V8Identity.loadFrom(jdbc, "test");
    }

    @AfterEach
    void tearDown() {
        V8Identity.reset();
        if (ds != null) {
            ds.destroy();
        }
    }

    @Test
    void resolvesAllTokenKindsToRepoIdsInIdMode() {
        assertThat(V8Identity.isIdMode()).isTrue();
        // 物理路径（任意大小写/分隔符）→ repoId
        assertThat(V8Identity.resolveTokens(List.of("D:\\proj\\ALPHA", "d:/proj/alpha"))).containsExactly("repo_aaa");
        // repoId / repo: 前缀
        assertThat(V8Identity.resolveTokens(List.of("repo_bbb", "repo:repo_aaa"))).containsExactly("repo_bbb", "repo_aaa");
        // projectId / projectKey / project:<key> 展开为该项目全部仓库
        assertThat(V8Identity.resolveTokens(List.of("p1"))).containsExactly("repo_aaa", "repo_bbb");
        assertThat(V8Identity.resolveTokens(List.of("team-one"))).containsExactly("repo_aaa", "repo_bbb");
        assertThat(V8Identity.resolveTokens(List.of("project:p1"))).containsExactly("repo_aaa", "repo_bbb");
        // 多参数合并解析
        assertThat(V8Identity.resolveScopes("repo_ccc", List.of("repo_aaa"), "p2", null, null, List.of("repo_bbb")))
                .containsExactly("repo_ccc", "repo_aaa", "repo_bbb");
        // 单仓接口：多仓库项目 ID 展开为多个 → 拒绝；指定 repoId 或单个仓库路径可以
        assertThatThrownBy(() -> V8Identity.resolveSingleScope("p1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只接受单个仓库");
        assertThat(V8Identity.resolveSingleScope("D:/proj/alpha")).isEqualTo("repo_aaa");
        assertThat(V8Identity.resolveSingleScope("repo:repo_bbb")).isEqualTo("repo_bbb");
    }

    @Test
    void mapsStoredFilePathsBetweenRepoIdAndPhysicalRoot() {
        assertThat(V8Identity.fsPath("repo_aaa")).isEqualTo("d:/proj/alpha");
        assertThat(V8Identity.scopeKeyOfPath("D:/proj/alpha")).isEqualTo("repo_aaa");
        // id 模式：图谱存储 filePath 用 repoId/relative，不再写物理绝对路径
        assertThat(V8Identity.storedFilePath("repo_aaa", "D:\\proj\\alpha\\src\\main\\A.java"))
                .isEqualTo("repo_aaa/src/main/A.java");
        // 逆映射：读源码时还原物理路径
        assertThat(V8Identity.physicalOfStored("repo_aaa/src/main/A.java"))
                .isEqualTo("d:/proj/alpha/src/main/A.java");
        // 未登记 scope/外部路径保持原行为
        assertThat(V8Identity.storedFilePath("Z:/unknown", "Z:/unknown/src/X.java"))
                .isEqualTo("Z:/unknown/src/X.java");
        assertThat(V8Identity.physicalOfStored("C:/plain/A.java")).isEqualTo("C:/plain/A.java");
    }

    @Test
    void pathModeKeepsPhysicalPathsAndProjectPathResolverPreservesPriority() {
        jdbc.update("UPDATE v8_meta SET v = 'path' WHERE k = 'identity_mode'");
        V8Identity.loadFrom(jdbc, "test-path");
        assertThat(V8Identity.isIdMode()).isFalse();
        assertThat(V8Identity.resolveTokens(List.of("D:\\proj\\alpha"))).containsExactly("D:/proj/alpha");
        assertThat(V8Identity.scopeKeyOfPath("D:/proj/alpha")).isEqualTo("D:/proj/alpha");
        assertThat(V8Identity.storedFilePath("D:/proj/alpha", "D:\\proj\\alpha\\src\\A.java"))
                .isEqualTo("D:/proj/alpha/src/A.java");
        // ProjectPathResolver 旧语义：projectPaths 优先于 projectPath
        assertThat(ProjectPathResolver.resolve("single", List.of("a", "b"))).containsExactly("a", "b");
        assertThat(ProjectPathResolver.resolve("single", null)).containsExactly("single");
        assertThat(ProjectPathResolver.resolve(null, null)).isEmpty();
    }

    @Test
    void projectPathResolverResolvesTokensAgainstRegistry() {
        assertThat(ProjectPathResolver.resolve("repo_ccc", null)).containsExactly("repo_ccc");
        assertThat(ProjectPathResolver.resolve("D:/proj/alpha", null)).containsExactly("repo_aaa");
        assertThat(ProjectPathResolver.resolve(null, List.of("repo:repo_aaa", "p1")))
                .containsExactly("repo_aaa", "repo_bbb");
        assertThat(ProjectPathResolver.resolveSingle("D:/proj/alpha", null)).isEqualTo("repo_aaa");
    }

    @Test
    void dataQualityWarningsFlagMissingAndNonAbsoluteRoots() {
        // 测试夹具里的仓库目录都不存在
        assertThat(V8Identity.dataQualityWarnings())
                .anyMatch(w -> w.contains("仓库目录不存在") && w.contains("repo_aaa"));
        // 插入一个裸目录名仓库并刷新注册表 → 告警「不是绝对路径」
        jdbc.update("""
                INSERT INTO sys_project_repository (project_id, repo_id, repository_key, repository_name, canonical_root, git_branch_default, is_primary)
                VALUES ('p2', 'repo_bare', 'rk-bare', 'bare', 'external', 'master', 0)
                """);
        V8Identity.loadFrom(jdbc, "test");
        assertThat(V8Identity.dataQualityWarnings())
                .anyMatch(w -> w.contains("不是绝对路径") && w.contains("external"));
    }

    @Test
    void deterministicIdentityHelpersAreStable() {
        String id1 = V8Identity.deterministicRepoIdForPath("D:\\proj\\Alpha\\");
        String id2 = V8Identity.deterministicRepoIdForPath("d:/proj/alpha");
        assertThat(id1).isEqualTo(id2).startsWith("repo_").hasSize(21);
        assertThat(V8Identity.slugify("My Project 中文!")).isEqualTo("my-project-中文");
        assertThat(V8Identity.slugify("  ")).isEqualTo("project");
    }

    @Test
    void scopeDescriptionsCarryDisplayNameAndPhysicalPathForAgentPrompts() {
        assertThat(V8Identity.labelOfScope("repo_aaa")).isEqualTo("alpha-web");
        assertThat(V8Identity.labelOfScope("D:/proj/alpha")).isEqualTo("alpha-web");
        assertThat(V8Identity.describeScope("repo_aaa"))
                .contains("repo_aaa")
                .contains("仓库 alpha-web")
                .contains("物理路径 d:/proj/alpha");
        assertThat(V8Identity.describeScope("unknown-token")).isEqualTo("unknown-token");
        assertThat(V8Identity.labelOfScope("unknown-token")).isEqualTo("unknown-token");
    }
}
