package com.huawei.hisi.project.remote.service;

import com.huawei.hisi.project.remote.model.RemoteProject;
import com.huawei.hisi.project.remote.repository.RemoteProjectRepository;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * pullProject 异步链路修复回归：
 * - 失败必须落 clone_error（此前只打日志,前端收到 200 误判成功,永久僵尸任务）
 * - 成功刷新 last_sync_at 并清掉上一次 clone_error
 * - 仓库目录以 DB full_path 为单一事实源(不读失效的 app.project_dir)
 */
class RemoteProjectServicePullTest {

    @TempDir
    Path tempDir;

    private final GitCredentialService creds = new GitCredentialService("test-key-0123456789abcdef");

    private RemoteProject clonedProject(long id, String fullPath) {
        return RemoteProject.builder()
            .id(id)
            .name("svc")
            .gitUrl("file://" + tempDir.resolve("upstream").toString().replace('\\', '/'))
            .username("test")
            .localPath("svc")
            .cloneStatus("CLONED")
            .authType("PASSWORD")
            .fullPath(fullPath)
            .build();
    }

    @Test
    @DisplayName("拉取失败:写 clone_error、保持 CLONED、不刷新 last_sync_at")
    void pullProject_failure_writesCloneError() {
        RemoteProjectRepository repo = mock(RemoteProjectRepository.class);
        RemoteProject project = clonedProject(7L, tempDir.resolve("not-exists").toString());
        when(repo.findById(7L)).thenReturn(java.util.Optional.of(project));

        RemoteProjectService service = new RemoteProjectService(repo, creds);
        assertThatThrownBy(() -> service.pullProject(7L))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("Pull failed");

        verify(repo).updatePullError(eq(7L), anyString());
        verify(repo, never()).updateLastSyncAt(anyLong(), anyLong());
        verify(repo, never()).updateCloneStatus(anyLong(), anyString());
    }

    @Test
    @DisplayName("拉取成功(真实 JGit file:// 远程):刷新 last_sync_at 并清 clone_error,全程只信 full_path")
    void pullProject_success_updatesLastSyncAt_andUsesFullPath() throws Exception {
        // 1. 上游仓库:A 里先提交一次
        Path upstream = tempDir.resolve("upstream");
        try (Git gitA = Git.init().setDirectory(upstream.toFile()).call()) {
            Files.writeString(upstream.resolve("README.md"), "v1");
            gitA.add().addFilepattern(".").call();
            gitA.commit().setMessage("v1").setAuthor("t", "t@t").setCommitter("t", "t@t").call();
        }

        // 2. 克隆出工作副本 B,再在上游 A 追加一次提交(这样 B 拉取会有实际更新)
        Path clone = tempDir.resolve("clone");
        try (Git gitB = Git.cloneRepository()
            .setURI("file://" + upstream.toString().replace('\\', '/'))
            .setDirectory(clone.toFile())
            .call()) {
            // clone 成功即关闭
        }
        try (Git gitA = Git.open(upstream.toFile())) {
            Files.writeString(upstream.resolve("README.md"), "v2");
            gitA.add().addFilepattern(".").call();
            gitA.commit().setMessage("v2").setAuthor("t", "t@t").setCommitter("t", "t@t").call();
        }

        RemoteProjectRepository repo = mock(RemoteProjectRepository.class);
        // full_path 指向真实工作副本;app.project_dir 完全不被读取(静态 PROJECT_DIR 为空)
        RemoteProject project = clonedProject(8L, clone.toString());
        when(repo.findById(8L)).thenReturn(java.util.Optional.of(project));

        RemoteProjectService service = new RemoteProjectService(repo, creds);
        service.pullProject(8L);

        verify(repo).updateLastSyncAt(eq(8L), anyLong());
        // 成功清掉上一次 clone_error(保持 CLONED)
        verify(repo).updateCloneStatus(8L, "CLONED");
        verify(repo, never()).updatePullError(anyLong(), anyString());
    }
}
