package com.huawei.hisi.v8;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.Map;

/**
 * 启动时初始化 v8 身份注册表（见 {@link V8Identity}）。
 *
 * <p>模式判定（首次启动写 {@code v8_meta.identity_mode}）：
 * <ul>
 *   <li>{@code path_id_mapping} 已有行，或配置显式 {@code hisi.identity.mode=id} → {@code id}；</li>
 *   <li>旧库（已有 sys_project 或路径键表里有数据）且未迁移 → {@code path}（兼容旧数据，作用域仍为物理路径）；</li>
 *   <li>全新空库 → {@code id}（v8 默认用稳定 ID 作为作用域键）。</li>
 * </ul>
 * 同时补全既有行的 project_key / repo_id（不改写路径值；路径→ID 改写由初始化脚本完成）。
 */
@Slf4j
@Component
@DependsOn({"SQLiteSchemaInitializer", "workbenchSchemaInitializer"})
public class V8IdentityBootstrap {

    private final JdbcTemplate jdbcTemplate;
    private final String configuredMode;

    public V8IdentityBootstrap(JdbcTemplate jdbcTemplate,
                               @Value("${hisi.identity.mode:}") String configuredMode) {
        this.jdbcTemplate = jdbcTemplate;
        this.configuredMode = configuredMode == null ? "" : configuredMode.trim();
    }

    @PostConstruct
    public void init() {
        try {
            V8Schema.ensureSchema(jdbcTemplate);
            resolveMode();
            V8Identity.ensureIdentityRows(jdbcTemplate);
            V8Identity.loadFrom(jdbcTemplate, "startup");
            log.info("[V8Identity] 注册表已加载: mode={} repos={} source=startup", 
                    V8Identity.isIdMode() ? "id" : "path", V8Identity.allRepos().size());
            java.util.List<String> dq = V8Identity.dataQualityWarnings();
            if (!dq.isEmpty()) {
                log.warn("[V8Identity] 数据质量告警 {} 条（前 5 条，完整列表见 GET /api/v8/identity.warnings）: {}",
                        dq.size(), dq.subList(0, Math.min(5, dq.size())));
            }
        } catch (Exception e) {
            V8Identity.loadFrom(jdbcTemplate, "startup-failed");
            log.warn("[V8Identity] 初始化失败（按路径透传运行）: {}", e.getMessage());
        }
    }

    private void resolveMode() {
        try {
            List<Map<String, Object>> meta = jdbcTemplate.queryForList(
                    "SELECT v FROM v8_meta WHERE k = 'identity_mode'");
            if (!meta.isEmpty() && meta.get(0).get("v") != null && !String.valueOf(meta.get(0).get("v")).isBlank()) {
                return; // 已确定（迁移脚本或首次启动写入）
            }
            boolean hasMapping = count("SELECT COUNT(*) FROM path_id_mapping") > 0;
            boolean hasLegacy = count("SELECT COUNT(*) FROM sys_project") > 0
                    || count("SELECT COUNT(*) FROM sys_project_repository") > 0
                    || countPathData() > 0;
            String mode;
            if (hasMapping || "id".equalsIgnoreCase(configuredMode)) {
                mode = "id";
            } else if (hasLegacy) {
                mode = "path";
            } else if ("path".equalsIgnoreCase(configuredMode)) {
                mode = "path";
            } else {
                mode = "id";
            }
            jdbcTemplate.update("INSERT OR REPLACE INTO v8_meta (k, v) VALUES ('identity_mode', ?)", mode);
            log.info("[V8Identity] 首次判定身份模式: mode={} (mapping={}, legacyData={}, configured={})",
                    mode, hasMapping, hasLegacy, configuredMode);
        } catch (Exception e) {
            log.warn("[V8Identity] 模式判定失败: {}", e.getMessage());
        }
    }

    private long countPathData() {
        long total = 0;
        for (String table : V8Schema.PATH_TABLES) {
            try {
                String col = "architecture_diagnosis_snapshot".equals(table) ? "scope" : "project_path";
                if ("team_debt_issue_map".equals(table)) {
                    col = "project_path";
                }
                total += count("SELECT COUNT(*) FROM " + table + " WHERE " + col + " IS NOT NULL AND TRIM(" + col + ") <> ''");
            } catch (Exception ignored) {
            }
        }
        return total;
    }

    private long count(String sql) {
        try {
            Long n = jdbcTemplate.queryForObject(sql, Long.class);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }
}
