package com.huawei.hisi.agentcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CommandRunner（v7.0 M2.7）：真进程执行 + deadline 强杀 + stdout/stderr 分离（本机 node 可用）。
 */
class CommandRunnerTest {

    private final CommandRunner runner = CommandRunner.inheriting();

    @Test
    @DisplayName("真进程：stdout 捕获 + exitCode 透传 + 工作目录生效")
    void runsRealProcess() {
        CommandRunner.CommandOutcome outcome = runner.run(
                List.of("node", "-e", "console.log('hello-cli')"), Path.of(System.getProperty("java.io.tmpdir")),
                null, Map.of(), 30_000, () -> false, null);
        assertEquals(0, outcome.exitCode());
        assertTrue(outcome.stdout().contains("hello-cli"));

        CommandRunner.CommandOutcome failed = runner.run(
                List.of("node", "-e", "console.error('boom'); process.exit(3)"), null,
                null, Map.of(), 30_000, () -> false, null);
        assertEquals(3, failed.exitCode());
        assertTrue(failed.stderr().contains("boom"));
    }

    @Test
    @DisplayName("stdin 喂入 + deadline 强杀")
    void stdinAndDeadline() {
        CommandRunner.CommandOutcome echo = runner.run(
                List.of("node", "-e", "process.stdin.pipe(process.stdout)"), null,
                "来自stdin", Map.of(), 30_000, () -> false, null);
        assertTrue(echo.stdout().contains("来自stdin"));

        CommandRunner.CommandOutcome hang = runner.run(
                List.of("node", "-e", "setTimeout(()=>{}, 60000)"), null,
                null, Map.of(), 1_000, () -> false, null);
        assertTrue(hang.timedOut(), "deadline 到期必须强杀");
        assertTrue(hang.durationMs() < 30_000, "duration=" + hang.durationMs());
    }

    @Test
    @DisplayName("取消信号：cancelled 置位即杀进程")
    void cancels() {
        CommandRunner.CommandOutcome outcome = runner.run(
                List.of("node", "-e", "setTimeout(()=>{}, 60000)"), null,
                null, Map.of(), 30_000, () -> true, null);
        assertTrue(outcome.durationMs() < 10_000, "取消立即生效 duration=" + outcome.durationMs());
    }
}
