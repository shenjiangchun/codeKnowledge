package com.huawei.hisi.agentcli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 子进程执行器（v7.0 M2.7）：deadline 强制销毁 + stdin 喂提示词 + stdout/stderr 分离。
 * 独立成类便于测试注入；各适配器共用同一套进程回收纪律。
 */
public class CommandRunner {

    public record CommandOutcome(int exitCode, String stdout, String stderr, boolean timedOut, long durationMs) {}

    /** stdout/stderr 采集上限（默认 16MB，超出部分丢弃）——防止子进程无限输出把堆打爆。 */
    public static final int DEFAULT_MAX_CAPTURE_BYTES = 16 * 1024 * 1024;
    /** 单行字节上限（默认 8MB）：超长无换行输出不无限堆积在行缓冲里。 */
    static final int MAX_LINE_BYTES = 8 * 1024 * 1024;

    private final Map<String, String> baseEnv;
    private final int maxCaptureBytes;

    public CommandRunner(Map<String, String> baseEnv) {
        this(baseEnv, DEFAULT_MAX_CAPTURE_BYTES);
    }

    /** 测试用：可调小采集上限/行长上限。 */
    CommandRunner(Map<String, String> baseEnv, int maxCaptureBytes) {
        this.baseEnv = baseEnv;
        this.maxCaptureBytes = Math.max(1, maxCaptureBytes);
    }

    /** 探测：短超时跑 --version 类命令。 */
    public CommandOutcome probe(List<String> command, Path workdir, long timeoutMs) {
        return run(command, workdir, null, Map.of(), timeoutMs, () -> false, null);
    }

    public CommandOutcome run(List<String> command, Path workdir, String stdin, Map<String, String> env,
                              long deadlineMs, java.util.function.BooleanSupplier cancelled,
                              java.util.function.Consumer<String> stdoutLine) {
        CommandOutcome outcome = runOnce(command, workdir, stdin, env, deadlineMs, cancelled, stdoutLine);
        if (outcome.exitCode() != -127) {
            return outcome;
        }
        // Windows：Git Bash 拉起的 java 进程 PATH 是 /c/... 格式，且 CreateProcess 不做 PATHEXT 解析——
        // 裸命令名找不到可执行文件（error=2）。兜底：.cmd 后缀重试 + npm 全局目录绝对路径。
        String head = command.get(0);
        if (isWindows() && !head.toLowerCase().endsWith(".cmd") && !head.toLowerCase().endsWith(".exe")) {
            List<String> withCmd = new ArrayList<>(command);
            withCmd.set(0, head + ".cmd");
            CommandOutcome retried = runOnce(withCmd, workdir, stdin, env, deadlineMs, cancelled, stdoutLine);
            if (retried.exitCode() != -127) {
                return retried;
            }
            String appData = System.getenv("APPDATA");
            if (appData != null) {
                Path npmCmd = Path.of(appData, "npm", head + ".cmd");
                if (java.nio.file.Files.exists(npmCmd)) {
                    List<String> abs = new ArrayList<>(command);
                    abs.set(0, npmCmd.toString());
                    return runOnce(abs, workdir, stdin, env, deadlineMs, cancelled, stdoutLine);
                }
            }
        }
        return outcome;
    }

    private boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private CommandOutcome runOnce(List<String> command, Path workdir, String stdin, Map<String, String> env,
                                   long deadlineMs, java.util.function.BooleanSupplier cancelled,
                                   java.util.function.Consumer<String> stdoutLine) {
        long start = System.currentTimeMillis();
        ProcessBuilder pb = new ProcessBuilder(command);
        if (workdir != null) {
            pb.directory(workdir.toFile());
        }
        pb.environment().putAll(baseEnv);
        pb.environment().putAll(env);
        // 回环不劫持（代理环境机器上本地 MCP/回环探测会超时）
        String noProxy = pb.environment().getOrDefault("NO_PROXY", "");
        pb.environment().put("NO_PROXY", (noProxy.isBlank() ? "" : noProxy + ",") + "127.0.0.1,localhost,::1");
        Process process = null;
        try {
            process = pb.start();
            if (stdin != null) {
                process.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
                process.getOutputStream().close();
            }
            long deadline = System.currentTimeMillis() + deadlineMs;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread outPump = pump(process.getInputStream(), out, stdoutLine);
            Thread errPump = pump(process.getErrorStream(), err, null);
            boolean timedOut = false;
            boolean finished;
            while (true) {
                if (cancelled.getAsBoolean()) {
                    process.destroyForcibly();
                    break;
                }
                finished = process.waitFor(250, TimeUnit.MILLISECONDS);
                if (finished) {
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    timedOut = true;
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                    break;
                }
            }
            outPump.join(5000);
            errPump.join(5000);
            int exitCode = process.isAlive() ? -1 : process.exitValue();
            return new CommandOutcome(exitCode, out.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8), timedOut, System.currentTimeMillis() - start);
        } catch (IOException e) {
            return new CommandOutcome(-127, "", e.getMessage(), false, System.currentTimeMillis() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return new CommandOutcome(-130, "", "interrupted", false, System.currentTimeMillis() - start);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /**
     * 2026-12-30 REL-4：stdout 按行交付——{@code read()} 的块边界与行边界无关，之前把任意字节块当一行交给
     * NDJSON 解析（一块含多条 JSON 或一条被拆两块都会静默丢事件，多字节 UTF-8 跨块还会乱码）。
     * 现在缓冲到换行符才解码交付完整一行（去掉行尾 \r），EOF 时交付残留的最后一行；
     * 采集总量与单行长度都有上限，防止无界输出占满堆。
     */
    Thread pump(InputStream in, ByteArrayOutputStream sink, java.util.function.Consumer<String> lineListener) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            ByteArrayOutputStream lineBuf = lineListener != null ? new ByteArrayOutputStream() : null;
            long captured = 0;
            int n;
            try {
                while ((n = in.read(buf)) != -1) {
                    if (captured < maxCaptureBytes) {
                        int room = (int) Math.min(n, maxCaptureBytes - captured);
                        sink.write(buf, 0, room);
                        captured += room;
                    }
                    if (lineListener != null) {
                        int start = 0;
                        for (int i = 0; i < n; i++) {
                            if (buf[i] == '\n') {
                                appendLineBytes(lineBuf, buf, start, i - start);
                                emitLine(lineBuf, lineListener);
                                start = i + 1;
                            }
                        }
                        if (start < n) {
                            appendLineBytes(lineBuf, buf, start, n - start);
                        }
                    }
                }
                if (lineListener != null && lineBuf.size() > 0) {
                    emitLine(lineBuf, lineListener);
                }
            } catch (IOException ignored) {
                // 进程被强杀时流关闭属正常
            }
        }, "cli-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** 追加一行的字节到行缓冲（不超过 MAX_LINE_BYTES，超出丢弃）。 */
    private void appendLineBytes(ByteArrayOutputStream lineBuf, byte[] buf, int off, int len) {
        if (len <= 0) {
            return;
        }
        int room = MAX_LINE_BYTES - lineBuf.size();
        if (room > 0) {
            lineBuf.write(buf, off, Math.min(room, len));
        }
    }

    /** 交付完整一行（去行尾 \r，不跨多字节字符切分——整行一次 UTF-8 解码）。 */
    private static void emitLine(ByteArrayOutputStream lineBuf, java.util.function.Consumer<String> listener) {
        byte[] raw = lineBuf.toByteArray();
        lineBuf.reset();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') {
            len--;
        }
        listener.accept(new String(raw, 0, len, StandardCharsets.UTF_8));
    }

    /** 便捷：默认环境（继承 + baseEnv）。 */
    public static CommandRunner inheriting() {
        return new CommandRunner(Map.of());
    }
}
