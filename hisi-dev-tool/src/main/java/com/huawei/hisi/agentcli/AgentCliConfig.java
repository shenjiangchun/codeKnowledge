package com.huawei.hisi.agentcli;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenCode 家族三实例注册（v7.0 M2.7）：一个后端 + 三个参数差异表。
 */
@Configuration
public class AgentCliConfig {

    @Bean
    public CliAdapter opencodeAdapter() {
        return new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.OPENCODE, CommandRunner.inheriting());
    }

    @Bean
    public CliAdapter codeartsAdapter() {
        return new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.CODEARTS, CommandRunner.inheriting());
    }

    @Bean
    public CliAdapter devecoAdapter() {
        return new OpenCodeFamilyAdapter(OpenCodeFamilyAdapter.DEVECO, CommandRunner.inheriting());
    }
}
