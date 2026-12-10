package com.huawei.hisi.runtime;

import com.huawei.hisi.agentcli.PiCliAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * HiSi 链执行器选择（v7.0 M2.9）：hisi-runtime.executor = pi（真 LLM）/ echo（演示与 E2E）。
 */
@Configuration
public class HiSiRuntimeConfig {

    @Bean
    public PiChainExecutor piChainExecutor(PiCliAdapter pi) {
        return new PiChainExecutor(pi);
    }

    @Bean
    @Primary
    public ChainExecutor chainExecutor(PiChainExecutor pi,
                                       @Value("${hisi-runtime.executor:pi}") String mode) {
        return "echo".equalsIgnoreCase(mode) ? new EchoChainExecutor() : pi;
    }
}
