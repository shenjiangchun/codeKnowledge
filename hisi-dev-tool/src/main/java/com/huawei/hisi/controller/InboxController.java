package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.NotificationService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 站内收件箱（v7.0 M1.8）：通知列表/未读数/单条已读/全部已读。
 * 本人数据（user_id 由登录身份推导），写操作经拦截器放行登录态后在此按 owner 隔离。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/inbox")
@RequiredArgsConstructor
public class InboxController {

    private final NotificationService notificationService;
    private final UserRepository userRepository;

    private Long userIdOf(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (ctx == null) {
            return null;
        }
        return userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
    }

    @GetMapping
    public ApiResponse<List<NotificationService.Notification>> list(HttpServletRequest request) {
        Long userId = userIdOf(request);
        if (userId == null) {
            return ApiResponse.<List<NotificationService.Notification>>builder().code(401).message("请先登录").build();
        }
        return ApiResponse.success(notificationService.listMine(userId));
    }

    @GetMapping("/unread-count")
    public ApiResponse<Map<String, Object>> unreadCount(HttpServletRequest request) {
        Long userId = userIdOf(request);
        if (userId == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        return ApiResponse.success(Map.of("unread", notificationService.unreadCount(userId)));
    }

    @PutMapping("/{id}/read")
    public ApiResponse<Void> markRead(HttpServletRequest request, @PathVariable Long id) {
        Long userId = userIdOf(request);
        if (userId == null) {
            return ApiResponse.<Void>builder().code(401).message("请先登录").build();
        }
        boolean ok = notificationService.markRead(userId, id);
        return ok ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("通知不存在或已读").build();
    }

    @PutMapping("/read-all")
    public ApiResponse<Map<String, Object>> markAllRead(HttpServletRequest request) {
        Long userId = userIdOf(request);
        if (userId == null) {
            return ApiResponse.<Map<String, Object>>builder().code(401).message("请先登录").build();
        }
        int updated = notificationService.markAllRead(userId);
        return ApiResponse.success(Map.of("updated", updated));
    }
}
