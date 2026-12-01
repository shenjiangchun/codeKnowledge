package com.huawei.hisi.workbench.intranet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.huawei.hisi.workbench.intranet.config.IntranetPlatformProperties;
import com.huawei.hisi.workbench.intranet.model.IntranetIssue;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 内网平台适配器抽象基类 —— 承载子类共用的通用逻辑。
 *
 * <p>子类只需要实现平台相关部分（{@link #fetchIssues()}、{@link #testConnection()}、
 * {@link #platformKey()}、{@link #displayName()}），映射、itemKey、开关判定、
 * HTTP 客户端（超时）都由基类提供。</p>
 *
 * <p><b>契约要点</b></p>
 * <ul>
 *   <li>itemKey = {@code intranet:<platformKey>:<projectPath>:<sha16(externalId)>}，
 *       sha16 与 {@code DebtItemSyncService.sha16} 同款（SHA-256 前 8 字节），保证同平台同问题稳定去重；</li>
 *   <li>source 恒为 {@link WorkbenchItem#SOURCE_INTRANET}，平台归属写入 source_ref_json；</li>
 *   <li>severity/confidence 由平台原值归一化为 P0/P1/P2 与 high/medium/low；</li>
 *   <li>开关：全局 {@code workbench.intranet.enabled} 与平台 {@code platforms.<key>.enabled} 同时满足。</li>
 * </ul>
 */
@Slf4j
public abstract class AbstractIntranetPlatformAdapter implements IntranetPlatformAdapter {

    protected final IntranetPlatformProperties properties;
    protected final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    protected AbstractIntranetPlatformAdapter(IntranetPlatformProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        IntranetPlatformProperties.Platform cfg = platformConfig();
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(cfg != null ? cfg.getConnectTimeoutMs() : 3000, TimeUnit.MILLISECONDS)
                .readTimeout(cfg != null ? cfg.getReadTimeoutMs() : 10000, TimeUnit.MILLISECONDS)
                .writeTimeout(cfg != null ? cfg.getReadTimeoutMs() : 10000, TimeUnit.MILLISECONDS)
                .build();
    }

    /** 本平台配置段（可能为 null：配置里没有该 platformKey）。 */
    protected final IntranetPlatformProperties.Platform platformConfig() {
        return properties.getPlatforms().get(platformKey());
    }

    @Override
    public boolean isEnabled() {
        IntranetPlatformProperties.Platform cfg = platformConfig();
        return properties.isEnabled() && cfg != null && cfg.isEnabled();
    }

    /** 供子类发请求的 HTTP 客户端（超时已按平台配置）。 */
    protected final OkHttpClient httpClient() {
        return httpClient;
    }

    /** 未启用时打一条 WARN 后返回空列表；子类调用 fetchIssues 前先经本方法。 */
    protected final List<IntranetIssue> fetchIfEnabled() {
        if (!isEnabled()) {
            log.warn("[Intranet:{}] 平台未启用（全局 enabled={}），跳过拉取",
                    platformKey(), properties.isEnabled());
            return List.of();
        }
        return fetchIssues();
    }

    @Override
    public List<WorkbenchItem> sync() {
        return fetchIfEnabled().stream().map(this::toWorkbenchItem).toList();
    }

    /** itemKey 约定（稳定去重，与 DebtItemSyncService 的 source:project:hash 风格一致）。 */
    protected final String itemKeyOf(String projectPath, String externalId) {
        String project = projectPath == null ? "" : projectPath.replace('\\', '/');
        return "intranet:" + platformKey() + ":" + project + ":" + sha16(externalId);
    }

    /**
     * 平台问题 → 工作台待办默认映射。
     * 子类如需特殊字段换算可覆盖本方法（先 super.toWorkbenchItem 再改字段）。
     */
    protected WorkbenchItem toWorkbenchItem(IntranetIssue issue) {
        String project = issue.getProjectPath() == null ? "" : issue.getProjectPath().replace('\\', '/');
        long now = Instant.now().getEpochSecond();
        return WorkbenchItem.builder()
                .itemKey(itemKeyOf(project, issue.getExternalId()))
                .source(WorkbenchItem.SOURCE_INTRANET)
                .projectPath(project)
                .title(issue.getTitle())
                .location(issue.getLocation())
                .severity(normalizeSeverity(issue.getSeverity()))
                .status(WorkbenchItem.STATUS_NEW)
                .confidence(normalizeConfidence(issue.getConfidence()))
                .why(issue.getWhy())
                .suggestion(issue.getSuggestion())
                .evidenceJson(issue.getEvidenceJson())
                .sourceRefJson(buildSourceRef(issue))
                .occurrenceCount(1)
                .firstSeenAt(issue.getFirstSeenAt() != null ? issue.getFirstSeenAt() : now)
                .lastSeenAt(issue.getLastSeenAt() != null ? issue.getLastSeenAt() : now)
                .build();
    }

    /** 平台原值 → P0/P1/P2（未知一律 P2，宁可降级不可放大）。 */
    protected final String normalizeSeverity(String raw) {
        if (raw == null) {
            return "P2";
        }
        String upper = raw.trim().toUpperCase();
        return switch (upper) {
            case "P0", "0", "CRITICAL", "严重", "紧急" -> "P0";
            case "P1", "1", "HIGH", "高" -> "P1";
            default -> "P2";
        };
    }

    /** 平台原值 → high/medium/low（未知一律 medium）。 */
    protected final String normalizeConfidence(String raw) {
        if (raw == null) {
            return "medium";
        }
        String lower = raw.trim().toLowerCase();
        return switch (lower) {
            case "high", "高" -> "high";
            case "low", "低" -> "low";
            default -> "medium";
        };
    }

    /** source_ref_json = {platformKey, externalId, ref(平台原始引用)}。 */
    private String buildSourceRef(IntranetIssue issue) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("platformKey", platformKey());
            node.put("externalId", issue.getExternalId());
            node.put("ref", issue.getSourceRefJson());
            return objectMapper.writeValueAsString(node);
        } catch (Exception e) {
            // 序列化失败不阻断候选生成：退回最小 JSON
            return "{\"platformKey\":\"" + platformKey() + "\",\"externalId\":\"" + issue.getExternalId() + "\"}";
        }
    }

    /** 与 DebtItemSyncService.sha16 同款：SHA-256 前 8 字节 hex，失败退回 hashCode。 */
    protected static String sha16(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", hash[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((text == null ? "" : text).hashCode());
        }
    }
}
