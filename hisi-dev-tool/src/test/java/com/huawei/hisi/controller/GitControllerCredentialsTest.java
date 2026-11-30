package com.huawei.hisi.controller;

import com.huawei.hisi.project.remote.service.RemoteProjectService;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 凭据单一事实源回归:找不到 remote_project 登记凭据必须抛异常,
 * 禁止回落 placeholder/全局账号(历史上回落 placeholder 导致 401 且不可审计)。
 */
class GitControllerCredentialsTest {

    private GitController controller;
    private RemoteProjectService remoteProjectService;

    @BeforeEach
    void setUp() {
        controller = new GitController();
        remoteProjectService = mock(RemoteProjectService.class);
        ReflectionTestUtils.setField(controller, "remoteProjectService", remoteProjectService);
    }

    private CredentialsProvider invoke(String path) {
        return (CredentialsProvider) ReflectionTestUtils.invokeMethod(
            controller, "getCredentialsProvider", path
        );
    }

    @Test
    @DisplayName("DB 有登记凭据时直接返回(反斜杠路径由 service 归一化)")
    void returnsProjectCredentialsWhenRegistered() {
        UsernamePasswordCredentialsProvider provider =
            new UsernamePasswordCredentialsProvider("user", "pwd");
        when(remoteProjectService.resolveCredentialsByPath("C:\\code\\svc"))
            .thenReturn(Optional.of(provider));

        CredentialsProvider result = invoke("C:\\code\\svc");
        assertThat(result).isSameAs(provider);
    }

    @Test
    @DisplayName("DB 无登记凭据时抛异常并提示补录,不再回落 placeholder")
    void throwsWhenNoCredentialRegistered() {
        when(remoteProjectService.resolveCredentialsByPath("C:\\code\\svc"))
            .thenReturn(Optional.empty());

        assertThatThrownBy(() -> invoke("C:\\code\\svc"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("补录");
    }

    @Test
    @DisplayName("空路径同样抛异常")
    void throwsForBlankPath() {
        assertThatThrownBy(() -> invoke("  "))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("补录");
    }
}
