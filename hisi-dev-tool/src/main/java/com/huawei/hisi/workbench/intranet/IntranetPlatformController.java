package com.huawei.hisi.workbench.intranet;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.workbench.service.DebtItemSyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 内网平台接入接口（聚合层，/api/workbench/intranet/**）。
 *
 * <p>鉴权同 {@code /api/workbench/**}（AdminOnlyInterceptor：读需登录、写需管理员）。
 * 环境未确认前只有 noop 占位平台，注册表与自检接口用于对接前摸底。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/workbench/intranet")
@RequiredArgsConstructor
public class IntranetPlatformController {

    private final IntranetPlatformRegistry registry;
    private final DebtItemSyncService debtItemSyncService;

    /** 平台注册表：platformKey / displayName / enabled。 */
    @GetMapping("/platforms")
    public ApiResponse<List<Map<String, Object>>> platforms() {
        return ApiResponse.success(registry.platformStatus());
    }

    /** 连通性自检：能触达平台鉴权成功返回 ok=true。 */
    @PostMapping("/test-connection/{platformKey}")
    public ApiResponse<IntranetPlatformRegistry.ConnectionTestResult> testConnection(
            @PathVariable String platformKey) {
        IntranetPlatformRegistry.ConnectionTestResult result = registry.testConnection(platformKey);
        log.info("[Intranet] test-connection {}: ok={} {}", platformKey, result.ok(), result.message());
        return ApiResponse.success(result);
    }

    /** 手动聚合（与 /api/workbench/items/sync 同链路，含日志/架构/内网全部来源）。 */
    @PostMapping("/pull")
    public ApiResponse<DebtItemSyncService.SyncStats> pull() {
        DebtItemSyncService.SyncStats stats = debtItemSyncService.sync();
        return ApiResponse.success(stats);
    }
}
