package com.huawei.hisi.neo4j;

import org.junit.jupiter.api.Assumptions;

/**
 * 连接本机 Neo4j 的集成测试用的口令。
 *
 * <p>口令不写在测试代码里（仓库是公开的）：只取环境变量 {@code NEO4J_PASSWORD}
 * （.env 通道已移除——本项目只用 Spring 配置与真实环境变量）；没有时跳过测试而不是失败。
 */
final class Neo4jTestSupport {

    private static final String VAR = "NEO4J_PASSWORD";

    private Neo4jTestSupport() {
    }

    static String requirePassword() {
        String password = System.getenv(VAR);
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "未配置 Neo4j 口令（环境变量 NEO4J_PASSWORD），跳过");
        return password;
    }
}
