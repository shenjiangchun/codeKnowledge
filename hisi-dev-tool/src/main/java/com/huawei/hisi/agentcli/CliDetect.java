package com.huawei.hisi.agentcli;

/**
 * CLI 探测结果（v7.0 M2.7）：本机是否安装 + 版本。
 */
public record CliDetect(String cli, boolean installed, String version, String note) {

    public static CliDetect absent(String cli, String note) {
        return new CliDetect(cli, false, null, note);
    }

    public static CliDetect installed(String cli, String version) {
        return new CliDetect(cli, true, version, null);
    }
}
