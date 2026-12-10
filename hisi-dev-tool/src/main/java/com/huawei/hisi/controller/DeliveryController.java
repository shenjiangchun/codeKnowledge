package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.NotificationDeliveryRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 渠道投递记录（v7.0 M1.9）：管理员查看 WeLink/邮件桩收到的推送。
 * 真实推送（M3）后此处即各渠道的投递审计。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/integrations/deliveries")
@RequiredArgsConstructor
public class DeliveryController {

    private final NotificationDeliveryRepository deliveryRepository;

    @GetMapping
    public ApiResponse<List<NotificationDeliveryRepository.Delivery>> list(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null || !ctx.isAdmin()) {
            return ApiResponse.<List<NotificationDeliveryRepository.Delivery>>builder()
                    .code(403).message("仅管理员可查看投递记录").build();
        }
        return ApiResponse.success(deliveryRepository.listRecent(100));
    }
}
