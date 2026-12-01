package com.huawei.hisi.workbench.intranet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.workbench.intranet.config.IntranetPlatformProperties;
import com.huawei.hisi.workbench.intranet.model.IntranetIssue;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 占位内网平台适配器 —— 真实内网平台协议未确认前的落位样板。
 *
 * <p>新平台接入时复制本类为 {@code XxxIntranetPlatformAdapter}：
 * 改 platformKey/displayName、实现 fetchIssues（协议与鉴权）、testConnection；
 * 基类负责映射/itemKey/开关。本类自身默认关闭，不产生任何待办。</p>
 */
@Slf4j
@Component
public class NoopIntranetPlatformAdapter extends AbstractIntranetPlatformAdapter {

    public static final String PLATFORM_KEY = "noop";

    public NoopIntranetPlatformAdapter(IntranetPlatformProperties properties, ObjectMapper objectMapper) {
        super(properties, objectMapper);
    }

    @Override
    public String platformKey() {
        return PLATFORM_KEY;
    }

    @Override
    public String displayName() {
        return "占位平台（环境未确认）";
    }

    @Override
    public List<IntranetIssue> fetchIssues() {
        log.warn("[Intranet:noop] 占位适配器不拉取任何数据；真实内网平台协议确认后替换为具体子类");
        return List.of();
    }

    @Override
    public boolean testConnection() {
        log.warn("[Intranet:noop] 环境未确认，占位适配器无法连接任何内网平台");
        return false;
    }
}
