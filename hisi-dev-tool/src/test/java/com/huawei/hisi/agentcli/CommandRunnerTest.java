package com.huawei.hisi.agentcli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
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

    @Test
    @DisplayName("REL-4：字节按 1 字节分块到达时仍按完整行交付（含中文跨块不截断、CRLF 去 \\r）")
    void pumpDeliversCompleteLinesEvenWhenBytesSplit() throws Exception {
        byte[] raw = "{\"a\":\"中文\"}\n{\"b\":2}\r\n{\"tail\":true}".getBytes(StandardCharsets.UTF_8);
        InputStream oneByteAtATime = new InputStream() {
            int pos = 0;

            @Override
            public int read() {
                return pos < raw.length ? (raw[pos++] & 0xFF) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= raw.length) {
                    return -1;
                }
                b[off] = raw[pos++];
                return 1;
            }
        };
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Thread t = runner.pump(oneByteAtATime, sink, lines::add);
        t.join(3000);
        assertEquals(List.of("{\"a\":\"中文\"}", "{\"b\":2}", "{\"tail\":true}"), lines);
        assertEquals(new String(raw, StandardCharsets.UTF_8), sink.toString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("REL-4：stdout 采集有上限（超出丢弃），行监听不受采集上限影响")
    void stdoutCaptureIsCapped() throws Exception {
        byte[] raw = "0123456789ABCDEF\n".getBytes(StandardCharsets.UTF_8);
        CommandRunner small = new CommandRunner(Map.of(), 8);
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        List<String> lines = new ArrayList<>();
        Thread t = small.pump(new ByteArrayInputStream(raw), sink, lines::add);
        t.join(3000);
        assertEquals(8, sink.size(), "采集应封顶 8 字节");
        assertEquals(List.of("0123456789ABCDEF"), lines);
    }
}
