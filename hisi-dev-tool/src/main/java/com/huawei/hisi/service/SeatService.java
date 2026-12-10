package com.huawei.hisi.service;

import com.huawei.hisi.repository.SeatRepository;
import com.huawei.hisi.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 席位与配额（v7.0 M5.6）：达上限 → 收件箱提醒 root（不阻断建号，仅提醒）。
 */
@Slf4j
@Service
public class SeatService {

    private final SeatRepository seatRepository;
    private final UserRepository userRepository;
    private final NotificationService notificationService;

    public SeatService(SeatRepository seatRepository, UserRepository userRepository,
                       NotificationService notificationService) {
        this.seatRepository = seatRepository;
        this.userRepository = userRepository;
        this.notificationService = notificationService;
    }

    /** 建号后调用：占用达上限 → 提醒 root。 */
    public void checkAndRemind() {
        if (!seatRepository.atOrOverLimit()) {
            return;
        }
        userRepository.findByUsername("root").ifPresent(root ->
                notificationService.notify(root.id(), NotificationService.TYPE_SEAT_WARNING,
                        null, null, "席位已用满/超限（" + seatRepository.usedCount()
                                + "/" + seatRepository.getLimit() + "），请评估扩容或停用账号"));
        log.info("[Seat] 席位达上限 {}/{}，已提醒 root", seatRepository.usedCount(), seatRepository.getLimit());
    }
}
