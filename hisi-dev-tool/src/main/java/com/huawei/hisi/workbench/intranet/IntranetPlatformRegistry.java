package com.huawei.hisi.workbench.intranet;

import com.huawei.hisi.workbench.model.WorkbenchItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 内网平台适配器注册表 —— 自动发现所有 {@link IntranetPlatformAdapter} Bean，
 * 是工作台聚合链路与具体平台之间的唯一入口。
 */
@Slf4j
@Service
public class IntranetPlatformRegistry {

    private final Map<String, IntranetPlatformAdapter> adapters;

    public IntranetPlatformRegistry(List<IntranetPlatformAdapter> adapterList) {
        // platformKey 重复时保留第一个 Bean（Spring 注入顺序），并告警
        Map<String, IntranetPlatformAdapter> map = new LinkedHashMap<>();
        for (IntranetPlatformAdapter adapter : adapterList) {
            IntranetPlatformAdapter prev = map.putIfAbsent(adapter.platformKey(), adapter);
            if (prev != null) {
                log.warn("[Intranet] 平台 key 重复: {}，保留第一个实现 {}", adapter.platformKey(), prev.getClass().getSimpleName());
            }
        }
        this.adapters = map;
        log.info("[Intranet] 注册内网平台适配器 {} 个: {}", adapters.size(),
                adapters.values().stream().map(a -> a.platformKey() + (a.isEnabled() ? "(启用)" : "(停用)"))
                        .collect(Collectors.joining(", ")));
    }

    /** 全部注册的平台（含停用）。 */
    public List<IntranetPlatformAdapter> allAdapters() {
        return List.copyOf(adapters.values());
    }

    /** 仅启用的平台（全局开关 + 平台开关）。 */
    public List<IntranetPlatformAdapter> enabledAdapters() {
        return adapters.values().stream().filter(IntranetPlatformAdapter::isEnabled).toList();
    }

    public Optional<IntranetPlatformAdapter> byKey(String platformKey) {
        return Optional.ofNullable(adapters.get(platformKey));
    }

    /** 连通性自检结果。 */
    public record ConnectionTestResult(String platformKey, boolean ok, String message) {
    }

    /** 对指定平台做连通性自检；平台不存在返回 ok=false + 说明。 */
    public ConnectionTestResult testConnection(String platformKey) {
        IntranetPlatformAdapter adapter = adapters.get(platformKey);
        if (adapter == null) {
            return new ConnectionTestResult(platformKey, false,
                    "平台未注册: " + platformKey + "（可用平台: " + adapters.keySet() + "）");
        }
        if (!adapter.isEnabled()) {
            return new ConnectionTestResult(platformKey, false, "平台未启用（workbench.intranet.enabled / platforms." + platformKey + ".enabled）");
        }
        try {
            boolean ok = adapter.testConnection();
            return new ConnectionTestResult(platformKey, ok, ok ? "连接成功" : "连接失败（详见后端日志）");
        } catch (Exception e) {
            return new ConnectionTestResult(platformKey, false, "连接异常: " + e.getMessage());
        }
    }

    /** 拉取所有启用平台的待办（未启用平台为空贡献）。 */
    public List<WorkbenchItem> pullAll() {
        List<WorkbenchItem> items = new ArrayList<>();
        for (IntranetPlatformAdapter adapter : enabledAdapters()) {
            try {
                items.addAll(adapter.sync());
            } catch (Exception e) {
                // 单平台失败不阻断其它平台与整条同步链路
                log.error("[Intranet:{}] 拉取失败: {}", adapter.platformKey(), e.getMessage(), e);
            }
        }
        return items;
    }

    /** 平台状态一览（注册表接口用）。 */
    public List<Map<String, Object>> platformStatus() {
        return allAdapters().stream().map((Function<IntranetPlatformAdapter, Map<String, Object>>) adapter -> {
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("platformKey", adapter.platformKey());
            status.put("displayName", adapter.displayName());
            status.put("enabled", adapter.isEnabled());
            return status;
        }).toList();
    }
}
