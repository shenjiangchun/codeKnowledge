package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.SeatRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 席位与配额（v7.0 M5.6）：仅管理员可读/写（统计与实际一致口径 = 活跃账号数）。
 */
@RestController
@RequestMapping("/api/team/seats")
@RequiredArgsConstructor
public class SeatController {

    private final SeatRepository seatRepository;

    @GetMapping
    public ApiResponse<Map<String, Object>> status(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("仅管理员可查看席位").build();
        }
        int limit = seatRepository.getLimit();
        int used = seatRepository.usedCount();
        return ApiResponse.success(Map.of(
                "limit", limit, "used", used, "atLimit", limit > 0 && used >= limit));
    }

    @PutMapping
    public ApiResponse<Map<String, Object>> setLimit(HttpServletRequest request,
                                                     @RequestBody Map<String, Object> body) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("仅管理员可调整席位").build();
        }
        if (!(body.get("limit") instanceof Number n) || n.intValue() < 1) {
            return ApiResponse.<Map<String, Object>>builder().code(400).message("limit 必须为正整数").build();
        }
        seatRepository.setLimit(n.intValue());
        return ApiResponse.success(Map.of("limit", seatRepository.getLimit(),
                "used", seatRepository.usedCount()));
    }
}
