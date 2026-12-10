package com.huawei.hisi.service.channel;

import com.huawei.hisi.repository.NotificationDeliveryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 邮件渠道（v7.0 M1.9 桩）：SMTP 外呼留待 M3，桩实现写入投递记录表（模拟件）。
 */
@Slf4j
@Component
public class EmailChannel implements NotificationChannel {

    public static final String CHANNEL = "email";

    private final NotificationDeliveryRepository deliveryRepository;

    public EmailChannel(NotificationDeliveryRepository deliveryRepository) {
        this.deliveryRepository = deliveryRepository;
    }

    @Override
    public String name() {
        return CHANNEL;
    }

    @Override
    public void push(NotificationChannel.NotificationEvent event) {
        deliveryRepository.record(CHANNEL, event.type(), event.body(), event.deepLink());
        log.info("[Channel] 邮件桩收到推送 type={} body={}", event.type(), event.body());
    }
}
