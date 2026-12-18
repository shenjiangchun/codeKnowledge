package com.huawei.hisi.project.remote.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.Optional;

import com.huawei.hisi.project.remote.model.RemoteProject;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * findByPath 路径分隔符归一化回归测试：
 * Windows getAbsolutePath() 输出反斜杠、DB 存正斜杠,历史上精确匹配失败导致凭据回落 placeholder。
 */
class RemoteProjectRepositoryTest {

    @TempDir
    Path tempDir;

    private RemoteProjectRepository repository;

    @BeforeEach
    void setUp() {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("test.db"));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE remote_project (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, git_url TEXT, username TEXT, " +
            "encrypted_password TEXT, branch TEXT, local_path TEXT, clone_status TEXT, " +
            "clone_error TEXT, last_sync_at INTEGER, created_at INTEGER, auth_type TEXT, " +
            "ssh_key_path TEXT, encrypted_token TEXT, group_id INTEGER, full_path TEXT)");
        // 有 full_path 的项目（正斜杠固化）
        jdbc.update("INSERT INTO remote_project (id, name, local_path, clone_status, full_path) " +
            "VALUES (1, 'alpha', 'alpha', 'CLONED', 'D:/codeknowledge/remote-repos/alpha')");
        // 旧数据：无 full_path，只有 local_path
        jdbc.update("INSERT INTO remote_project (id, name, local_path, clone_status, full_path) " +
            "VALUES (2, 'beta', 'beta', 'CLONED', NULL)");
        repository = new RemoteProjectRepository(jdbc);
    }

    @Test
    @DisplayName("正斜杠路径精确匹配 full_path（防回归）")
    void findByPath_forwardSlash_matchesFullPath() {
        Optional<RemoteProject> result = repository.findByPath("D:/codeknowledge/remote-repos/alpha");
        assertThat(result).isPresent();
        assertThat(result.get().getId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("反斜杠路径归一化后匹配 full_path（修复分隔符不匹配）")
    void findByPath_backslash_normalizedMatchesFullPath() {
        Optional<RemoteProject> result = repository.findByPath("D:\\codeknowledge\\remote-repos\\alpha");
        assertThat(result).isPresent();
        assertThat(result.get().getId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("旧数据无 full_path 时按目录名兜底匹配 local_path")
    void findByPath_noFullPath_matchesBasename() {
        Optional<RemoteProject> result = repository.findByPath("D:\\codeknowledge\\remote-repos\\beta");
        assertThat(result).isPresent();
        assertThat(result.get().getId()).isEqualTo(2L);
    }

    @Test
    @DisplayName("未登记路径返回 empty（上层据此抛未登记凭据）")
    void findByPath_unknown_returnsEmpty() {
        assertThat(repository.findByPath("D:\\codeknowledge\\remote-repos\\gamma")).isEmpty();
        assertThat(repository.findByPath("   ")).isEmpty();
    }
}
