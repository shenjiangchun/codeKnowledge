package com.huawei.hisi.agentcli;

/**
 * 通用 CLI 适配器（v7.0 M2.7）：探测 + 运行。
 * 实现须保证进程回收（deadline 强制销毁）与 stdout/stderr 分离（见 Windows argv 记忆）。
 */
public interface CliAdapter {

    /** CLI 名（registry 键）。 */
    String name();

    /** 本机探测：是否安装 + 版本。 */
    CliDetect detect();

    /** 跑一次任务：prompt 走 stdin，返回结果与事件；未安装返回 {@link CliRunResult#notInstalled}。 */
    CliRunResult run(CliRunRequest request);
}
