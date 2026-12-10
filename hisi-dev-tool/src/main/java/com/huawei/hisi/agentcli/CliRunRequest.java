package com.huawei.hisi.agentcli;

import java.nio.file.Path;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 一次 CLI 运行的请求（v7.0 M2.7）。
 * prompt 走 stdin（Windows argv 对双引号转义不完整，提示词进命令行是定时炸弹，见 PiFlowClient 注释）。
 */
public record CliRunRequest(String prompt, Path workdir, long deadlineMs,
                            Map<String, String> env,
                            BooleanSupplier cancelled,
                            Consumer<String> eventListener) {

    public static CliRunRequest of(String prompt, Path workdir, long deadlineMs) {
        return new CliRunRequest(prompt, workdir, deadlineMs, Map.of(), () -> false, null);
    }

    public CliRunRequest withEnv(Map<String, String> env) {
        return new CliRunRequest(prompt, workdir, deadlineMs, env, cancelled, eventListener);
    }

    public CliRunRequest withListener(Consumer<String> listener) {
        return new CliRunRequest(prompt, workdir, deadlineMs, env, cancelled, listener);
    }

    public static final long DEFAULT_DEADLINE_MS = 300_000L;
}
