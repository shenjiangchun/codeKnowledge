package com.huawei.hisi.agentcli;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 子进程执行器（v7.0 M2.7）：deadline 强制销毁 + stdin 喂提示词 + stdout/stderr 分离。
 * 独立成类便于测试注入；各适配器共用同一套进程回收纪律。
 */
public class CommandRunner {

    public record CommandOutcome(int exitCode, String stdout, String stderr, boolean timedOut, long durationMs) {}

    private final Map<String, String> baseEnv;

    public CommandRunner(Map<String, String> baseEnv) {
        this.baseEnv = baseEnv;
    }

    /** 探测：短超时跑 --version 类命令。 */
    public CommandOutcome probe(List<String> command, Path workdir, long timeoutMs) {
        return run(command, workdir, null, Map.of(), timeoutMs, () -> false, null);
    }

    public CommandOutcome run(List<String> command, Path workdir, String stdin, Map<String, String> env,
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

    private Thread pump(InputStream in, ByteArrayOutputStream sink, java.util.function.Consumer<String> lineListener) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[8192];
            int n;
            try {
                while ((n = in.read(buf)) != -1) {
                    sink.write(buf, 0, n);
                    if (lineListener != null) {
                        lineListener.accept(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                }
            } catch (IOException ignored) {
                // 进程被强杀时流关闭属正常
            }
        }, "cli-pump");
        t.setDaemon(true);
        t.start();
        return t;
    }

    /** 便捷：默认环境（继承 + baseEnv）。 */
    public static CommandRunner inheriting() {
        return new CommandRunner(Map.of());
    }
}
