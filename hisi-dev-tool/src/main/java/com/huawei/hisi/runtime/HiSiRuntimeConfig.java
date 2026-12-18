package com.huawei.hisi.runtime;

import com.huawei.hisi.agentcli.PiCliAdapter;
import com.huawei.hisi.piagent.PiFlowClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.nio.file.Path;
import java.util.Locale;

/**
 * HiSi 链执行器选择（v7.0 M2.9）：hisi-runtime.executor =
 * pi（带工具：先读代码出方案，在修复分支的 worktree 里改代码、跑回归——默认）/
 * pi-text（只出文字，改不了代码，诊断用；链引擎不会让它宣称交付）/
 * echo（演示与 E2E，无 LLM 开销）。
 */
@Configuration
public class HiSiRuntimeConfig {

    @Bean
    public PiChainExecutor piChainExecutor(PiCliAdapter pi) {
        return new PiChainExecutor(pi);
    }

    @Bean
    public TooledPiChainExecutor tooledPiChainExecutor(
            PiChainExecutor text, PiFlowClient piClient,
            @Value("${hisi.fix.worktree-base-dir:${user.home}/.hisi-devtool/worktrees}") String worktreeBaseDir,
            @Value("${workbench.fix.e2e.isolate-home:true}") boolean isolateHome,
            @Value("${hisi-runtime.push-branch:false}") boolean pushBranch) {
        // 团队链路的 worktree 放在工作台自动修复的同级目录 team/ 下，分支名即目录名
        return new TooledPiChainExecutor(text, piClient, Path.of(worktreeBaseDir).resolve("team"), isolateHome, pushBranch);
    }

    @Bean
    @Primary
    public ChainExecutor chainExecutor(PiChainExecutor text, TooledPiChainExecutor tooled,
                                       @Value("${hisi-runtime.executor:pi}") String mode) {
        return switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "echo" -> new EchoChainExecutor();
            case "pi-text" -> text;
            default -> tooled;
        };
    }
}
