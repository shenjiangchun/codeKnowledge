package com.huawei.hisi.service.channel;

/**
 * 通知渠道抽象（v7.0 M1.9）：收件箱事件同源出 WeLink/邮件；后续内网平台
 * （M3 真实推送）只需新增实现，不改调用方。
 */
public interface NotificationChannel {

    record NotificationEvent(String type, String body, String deepLink) {}

    String name();

    void push(NotificationEvent event);
}
