package com.huawei.hisi.neo4j;

import org.junit.jupiter.api.Assumptions;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 连接本机 Neo4j 的集成测试用的口令。
 *
 * <p>口令不写在测试代码里（仓库是公开的）：优先取环境变量 {@code NEO4J_PASSWORD}，其次读工作目录下
 * 未入库的 {@code .env.local}（后端运行时也从它取，v6.0 T1.6；模板见 {@code .env.local.example}）；
 * 两处都没有时跳过测试而不是失败。
 */
final class Neo4jTestSupport {

    private static final String VAR = "NEO4J_PASSWORD";
    /** 与 restart-backend.sh、后端导入保持同一格式：KEY=value，允许 export 前缀。 */
    private static final Pattern LINE = Pattern.compile("\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)");

    private Neo4jTestSupport() {
    }

    static String requirePassword() {
        String password = System.getenv(VAR);
        if (password == null || password.isBlank()) {
            password = fromLocalEnvFile();
        }
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "未配置 Neo4j 口令（环境变量 NEO4J_PASSWORD 或工作目录 .env.local 的 NEO4J_PASSWORD），跳过");
        return password;
    }

    private static String fromLocalEnvFile() {
        Path path = Path.of(".env.local");
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                Matcher matcher = LINE.matcher(line);
                if (matcher.matches() && VAR.equals(matcher.group(1))) {
                    String value = matcher.group(2).strip();
                    return value.isEmpty() ? null : value;
                }
            }
        } catch (Exception e) {
            // 读不了就当没配置：由调用方的 assume 决定跳过
        }
        return null;
    }
}
