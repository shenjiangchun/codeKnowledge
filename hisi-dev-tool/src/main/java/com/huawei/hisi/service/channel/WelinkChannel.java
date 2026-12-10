package com.huawei.hisi.service.channel;

import com.huawei.hisi.repository.NotificationDeliveryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * WeLink 群机器人渠道（v7.0 M1.9 桩）：不真正外呼，事件写入投递记录表
 * （模拟件），真实推送在 M3（内网资源）换实现。渠道抽象见 {@link NotificationChannel}。
 */
@Slf4j
@Component
public class WelinkChannel implements NotificationChannel {

    public static final String CHANNEL = "welink";

    private final NotificationDeliveryRepository deliveryRepository;

    public WelinkChannel(NotificationDeliveryRepository deliveryRepository) {
        this.deliveryRepository = deliveryRepository;
    }

    @Override
    public String name() {
        return CHANNEL;
    }

    @Override
    public void push(NotificationChannel.NotificationEvent event) {
        deliveryRepository.record(CHANNEL, event.type(), event.body(), event.deepLink());
        log.info("[Channel] WeLink 桩收到推送 type={} body={}", event.type(), event.body());
    }
}
