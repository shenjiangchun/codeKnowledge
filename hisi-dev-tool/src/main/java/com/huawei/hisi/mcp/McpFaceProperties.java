package com.huawei.hisi.mcp;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code /mcp} 双面的配置（v6.0 team-platform 2.2）。
 *
 * <ul>
 *   <li>{@code read-only-tools}：内网只读面暴露的工具名；</li>
 *   <li>{@code intranet-cidrs}：算作「内网」的来源地址段——回环固定是全量面，命中内网段才进只读面，其余拒绝；</li>
 *   <li>{@code trust-proxies}：信任其 {@code X-Forwarded-For} 的反向代理地址段——直连对端在其中时按转发头里的
 *       客户端地址判定来源，不在其中则忽略转发头。</li>
 * </ul>
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "hisi.mcp")
public class McpFaceProperties {

    /** 内网只读面暴露的工具名（application.yml 里有起步清单；完整清单与可查接口在 T2.4）。 */
    private List<String> readOnlyTools = new ArrayList<>();

    /** 算作「内网」的来源地址段（CIDR）。默认只有私网段；公司内网若用别的段（如 7.0.0.0/8）由环境变量追加。 */
    private List<String> intranetCidrs = new ArrayList<>(List.of(
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7"));

    /** 信任其 X-Forwarded-For 的反向代理地址段（CIDR）。默认只信任本机上的反代。 */
    private List<String> trustProxies = new ArrayList<>(List.of("127.0.0.0/8", "::1"));
}
