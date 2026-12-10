package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.service.RuntimeProtocolService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 运行时管理（v7.0 M2.3）：列表（管理员全部 / 本人自己的）、令牌轮换（30 天）与吊销。
 * 写操作走 ADMIN 闸（拦截器默认）；列表登录可读后按身份过滤。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/runtimes")
@RequiredArgsConstructor
public class RuntimeAdminController {

    private final RuntimeRepository runtimeRepository;
    private final RuntimeProtocolService protocolService;

    @GetMapping
    public ApiResponse<List<RuntimeRepository.RuntimeRow>> list(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return ApiResponse.<List<RuntimeRepository.RuntimeRow>>builder().code(401).message("请先登录").build();
        }
        List<RuntimeRepository.RuntimeRow> all = runtimeRepository.findAllRuntimes();
        if (ctx.isAdmin()) {
            return ApiResponse.success(all);
        }
        return ApiResponse.success(all.stream().filter(r -> ctx.username().equals(r.owner())).toList());
    }

    /** 轮换长期令牌：旧令牌立即失效，返回新令牌（仅此一次可见）。 */
    @PostMapping("/{id}/rotate")
    public ApiResponse<Map<String, Object>> rotate(@PathVariable Long id) {
        if (runtimeRepository.findRuntimeById(id).isEmpty()) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("运行时不存在").build();
        }
        String newToken = protocolService.rotateRuntimeToken(id);
        return ApiResponse.success(Map.of("runtimeToken", newToken,
                "ttlMs", RuntimeProtocolService.RUNTIME_TOKEN_TTL_MS));
    }

    /** 吊销：清令牌，全部请求 401，需管理员重新签发（rotate）。 */
    @PostMapping("/{id}/revoke")
    public ApiResponse<Void> revoke(@PathVariable Long id) {
        if (runtimeRepository.findRuntimeById(id).isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("运行时不存在").build();
        }
        protocolService.revokeRuntimeToken(id);
        return ApiResponse.success(null);
    }
}
