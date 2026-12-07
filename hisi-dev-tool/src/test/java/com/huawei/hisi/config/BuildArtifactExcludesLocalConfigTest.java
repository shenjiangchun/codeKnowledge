package com.huawei.hisi.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 构建产物不得带本机密钥文件（v6.0 T1.6）。
 *
 * <p>pom 的资源配置把 application-local.yml / .env* 排除在 process-resources 之外。这里守着这条：
 * 只要这类文件出现在运行时类路径（target/classes）上，打出来的 jar 里就也会有。
 */
@DisplayName("构建产物：不含本机密钥文件")
class BuildArtifactExcludesLocalConfigTest {

    @Test
    @DisplayName("application-local.yml 与 .env* 不在类路径上")
    void localConfigAndEnvFilesAreNotOnTheClasspath() {
        ClassLoader loader = BuildArtifactExcludesLocalConfigTest.class.getClassLoader();
        for (String name : List.of("application-local.yml", ".env.local", ".env.neo4j")) {
            assertNull(loader.getResource(name), name + " 不应出现在类路径上（pom 的资源排除失效了？）");
        }
    }
}
