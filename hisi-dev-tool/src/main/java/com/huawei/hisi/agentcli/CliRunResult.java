package com.huawei.hisi.agentcli;

import java.util.List;

/**
 * 一次 CLI 运行的结果（v7.0 M2.7）。
 */
public record CliRunResult(String cli, boolean ok, int exitCode, String output, String error,
                           List<String> events, long durationMs) {

    public static CliRunResult failure(String cli, String error, long durationMs) {
        return new CliRunResult(cli, false, -1, null, error, List.of(), durationMs);
    }

    public static CliRunResult notInstalled(String cli) {
        return new CliRunResult(cli, false, -1, null, "CLI 未安装", List.of(), 0);
    }
}
