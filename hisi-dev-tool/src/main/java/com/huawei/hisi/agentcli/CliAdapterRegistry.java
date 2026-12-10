package com.huawei.hisi.agentcli;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CLI 适配器注册表（v7.0 M2.7）：六 CLI → 适配器。
 * pi=内置、claude=本机已装；codex/dsh/codearts/deveco 未装 → 适配器保留、真机挂起待资源。
 */
@Slf4j
@Component
public class CliAdapterRegistry {

    private final Map<String, CliAdapter> adapters = new LinkedHashMap<>();

    public CliAdapterRegistry(List<CliAdapter> adapterList) {
        for (CliAdapter adapter : adapterList) {
            adapters.put(adapter.name(), adapter);
        }
    }

    public Optional<CliAdapter> adapter(String name) {
        return Optional.ofNullable(adapters.get(name));
    }

    public Map<String, CliDetect> detectAll() {
        Map<String, CliDetect> result = new LinkedHashMap<>();
        for (CliAdapter adapter : adapters.values()) {
            try {
                result.put(adapter.name(), adapter.detect());
            } catch (Exception e) {
                log.warn("[AgentCli] 探测 {} 失败: {}", adapter.name(), e.getMessage());
                result.put(adapter.name(), CliDetect.absent(adapter.name(), "探测异常: " + e.getMessage()));
            }
        }
        return result;
    }
}
