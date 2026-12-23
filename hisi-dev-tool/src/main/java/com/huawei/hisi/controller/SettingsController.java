package com.huawei.hisi.controller;

import com.huawei.hisi.config.ProxyConfig;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.PiAgentProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.*;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Settings Controller - provides REST API for reading/writing application.yml
 * Used by the Settings page in the frontend (both browser and Electron mode).
 *
 * <p>2026-12-15：读、写都仅管理员（拦截器）；返回给页面的配置里密钥值换成占位 {@value #MASK}，
 * 页面原样带回时保存接口沿用文件里原来的值（2026-12-14 真机核实：以前任意登录成员都能读到配置文件原文）。</p>
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private static final Logger log = LoggerFactory.getLogger(SettingsController.class);

    private final ProxyConfig proxyConfig;
    private final org.springframework.core.env.Environment environment;
    private final PiAgentProperties piAgentProperties;

    public SettingsController(ProxyConfig proxyConfig, org.springframework.core.env.Environment environment,
                              PiAgentProperties piAgentProperties) {
        this.proxyConfig = proxyConfig;
        this.environment = environment;
        this.piAgentProperties = piAgentProperties;
    }

    /**
     * Resolve the external config file path.
     * Priority: spring.config.additional-location > fallback to classpath resource.
     */
    private Path resolveConfigPath() {
        // Check common external locations
        String[] candidates = {
            System.getProperty("spring.config.additional-location", ""),
            System.getProperty("user.dir") + "/config/application.yml",
            System.getProperty("user.home") + "/.hisi-devtool/application.yml",
        };

        for (String raw : candidates) {
            if (raw == null || raw.isEmpty()) continue;
            // additional-location 是 Spring 的逗号分隔列表，且 DevToolApplication 挂进来的是 file:/// URI（2026-12-16）
            for (String candidate : raw.split(",")) {
                if (candidate.isBlank()) continue;
                Path p = toPath(candidate);
                if (p != null && Files.exists(p)) {
                    return p;
                }
            }
        }

        // Fallback: look for config/ next to the running jar
        Path jarDir = Paths.get(System.getProperty("user.dir"));
        Path configFile = jarDir.resolve("config").resolve("application.yml");
        if (Files.exists(configFile)) {
            return configFile;
        }

        return null;
    }

    /** 候选串 → Path：file:/// URI（additional-location 的形态）、目录、普通路径都认；解析不了返回 null。 */
    private static Path toPath(String candidate) {
        try {
            if (candidate.startsWith("file:")) {
                return Paths.get(java.net.URI.create(candidate));
            }
            return candidate.endsWith("/") || candidate.endsWith("\\")
                    ? Paths.get(candidate, "application.yml")
                    : Paths.get(candidate);
        } catch (Exception e) {
            return null;
        }
    }

    @GetMapping("/config")
    public ApiResponse<Map<String, Object>> getConfig() {
        Path configPath = resolveConfigPath();
        InputStream inputStream = null;
        String source = "classpath";

        try {
            if (configPath != null) {
                inputStream = Files.newInputStream(configPath);
                source = configPath.toString();
            } else {
                // Fallback to classpath application.yml
                ClassPathResource resource = new ClassPathResource("application.yml");
                if (resource.exists()) {
                    inputStream = resource.getInputStream();
                }
            }

            Map<String, Object> config = new LinkedHashMap<>();
            if (inputStream != null) {
                Yaml yaml = new Yaml();
                // 读取显式 UTF-8（与写入配对）：配置文件一律按 UTF-8 写，任何平台默认编码的读法都会读坏中文
                Map<String, Object> loaded = yaml.load(new java.io.InputStreamReader(inputStream, java.nio.charset.StandardCharsets.UTF_8));
                if (loaded != null) {
                    config.putAll(loaded);
                }
            } else {
                // 连 jar 里的默认配置都没有：不再报 500，返回空配置让页面渲染默认值（2026-12-16 角色复测：这个分支 500）
                source = "runtime";
            }
            // 页面展示的端口要以「现在实际在跑的」为准：文件里写的 8080 在部署层（profile/环境变量）可能已被覆盖
            String effectivePort = environment.getProperty("server.port");
            if (effectivePort != null) {
                @SuppressWarnings("unchecked")
                Map<String, Object> server = config.get("server") instanceof Map<?, ?>
                        ? (Map<String, Object>) config.get("server") : null;
                if (server == null) {
                    server = new LinkedHashMap<>();
                    config.put("server", server);
                }
                server.put("port", Integer.parseInt(effectivePort.trim()));
            }
            log.info("[Settings] Loaded config from {}", source);
            // 密钥值不返回原值（2026-12-14 真机核实：这个接口把配置文件原样返回）；接口本身仅管理员可读（拦截器）
            // P1-8（2026-12-18 体验轮）：${VAR:default} 模板变量在展示前展开成环境变量/系统属性实际值（取不到用默认值），
            // 不再让管理员对着「${CORS_ALLOWED_ORIGINS:*}」这种裸模板猜实际配置
            return ApiResponse.success(maskSecrets(expandPlaceholders(config)));
        } catch (IOException | NumberFormatException e) {
            log.error("[Settings] Failed to read config", e);
            return ApiResponse.error("Failed to read config: " + e.getMessage());
        } finally {
            if (inputStream != null) {
                try {
                    inputStream.close();
                } catch (IOException e) {
                    log.warn("[Settings] Failed to close input stream", e);
                }
            }
        }
    }

    @PostMapping("/config")
    public ApiResponse<Void> saveConfig(@RequestBody Map<String, Object> config) {
        Path configPath = resolveConfigPath();

        // If no external config exists, create one in user's home directory
        if (configPath == null) {
            String userHome = System.getProperty("user.home");
            Path configDir = Paths.get(userHome, ".hisi-devtool");
            configPath = configDir.resolve("application.yml");
            log.info("[Settings] Creating new config file at {}", configPath);
        }

        try {
            // 页面看到的是脱敏后的配置：原样带回来的占位换成文件里原来的值，不然一保存真值就被占位冲掉了
            Map<String, Object> existing = loadExisting(configPath);
            restoreMasked(config, existing);
            if (containsMask(config)) {
                return ApiResponse.error("有密钥还是脱敏占位、却对不上现有配置里的原值，这次没有保存（否则会把真值冲掉）；请重新打开设置页再试");
            }

            // Ensure parent directory exists
            Files.createDirectories(configPath.getParent());

            DumperOptions options = new DumperOptions();
            options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            options.setPrettyFlow(true);
            options.setIndent(2);
            options.setIndicatorIndent(0);

            Yaml yaml = new Yaml(options);
            // 显式 UTF-8：FileWriter 用平台默认编码（Windows GBK），中文配置写坏后
            // DevToolApplication 挂载的 additional-location 会在下次启动时以 UTF-8 读它，
            // 直接 MalformedInputException 拒绝启动（2026-12-22 真机复现）
            try (java.io.Writer writer = Files.newBufferedWriter(configPath, java.nio.charset.StandardCharsets.UTF_8)) {
                yaml.dump(config, writer);
            }

            log.info("[Settings] Config saved to {}", configPath);
            return ApiResponse.success(null);
        } catch (IOException e) {
            log.error("[Settings] Failed to save config", e);
            return ApiResponse.error("Failed to save config: " + e.getMessage());
        }
    }

    // ==================== 代理配置（运行时热修改） ====================

    /**
     * P8 修复（2026-12-22）：工具门禁模式与 SSH 主机清单此前在 UI 无处可看（体验轮 P0-2）。
     * 只读展示 + 指引：门禁模式改 application.yml（piagent.tool-permission.mode），SSH 主机清单是文件配置。
     */
    @GetMapping("/agent-safety")
    public ApiResponse<Map<String, Object>> agentSafety() {
        PiAgentProperties.ToolPermission tp = piAgentProperties.getToolPermission();
        PiAgentProperties.Ssh ssh = piAgentProperties.getSsh();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("toolPermissionMode", tp == null ? "auto" : tp.getMode());
        out.put("toolPermissionAudit", tp != null && tp.isAudit());
        String sshFile = ssh == null ? "" : ssh.getConfigFile();
        out.put("sshEnabled", ssh != null && ssh.isEnabled());
        out.put("sshConfigFile", (sshFile == null || sshFile.isBlank())
                ? Paths.get(System.getProperty("user.home"), ".hisi-devtool", "ssh.json").toString()
                : sshFile);
        out.put("sshConfigExists", Files.isRegularFile(Path.of(
                (sshFile == null || sshFile.isBlank())
                        ? Paths.get(System.getProperty("user.home"), ".hisi-devtool", "ssh.json").toString()
                        : sshFile)));
        return ApiResponse.success(out);
    }

    /**
     * 获取当前代理配置（代理密码用占位代替原值）
     */
    @GetMapping("/proxy")
    public ApiResponse<ProxyConfig.ProxySettings> getProxySettings() {
        ProxyConfig.ProxySettings settings = proxyConfig.getSettings();
        return ApiResponse.success(new ProxyConfig.ProxySettings(settings.enabled(), settings.host(), settings.port(),
                settings.type(), settings.username(), maskText(settings.password()), settings.nonProxyHosts(),
                settings.disableSslVerification()));
    }

    /**
     * 更新代理配置（立即生效，无需重启）
     * 同时持久化到 application.yml
     */
    @PostMapping("/proxy")
    public ApiResponse<Void> updateProxySettings(@RequestBody Map<String, Object> body) {
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        String host = (String) body.getOrDefault("host", "");
        int port = body.get("port") instanceof Number n ? n.intValue() : 0;
        String type = (String) body.getOrDefault("type", "HTTP");
        String username = (String) body.getOrDefault("username", "");
        String password = (String) body.getOrDefault("password", "");
        // 页面带回的是脱敏占位：沿用现在的密码（用户没改它）
        if (MASK.equals(password)) {
            password = proxyConfig.getSettings().password();
        }
        String nonProxyHosts = (String) body.getOrDefault("nonProxyHosts", "localhost,127.0.0.1");
        boolean disableSslVerification = Boolean.TRUE.equals(body.get("disableSslVerification"));

        // 1. 运行时生效
        proxyConfig.updateProxy(enabled, host, port, type, username, password, nonProxyHosts, disableSslVerification);

        // 2. 持久化到 application.yml
        Path configPath = resolveConfigPath();

        // If no external config exists, create one in user's home directory
        if (configPath == null) {
            String userHome = System.getProperty("user.home");
            Path configDir = Paths.get(userHome, ".hisi-devtool");
            configPath = configDir.resolve("application.yml");
            log.info("[Settings] Creating new config file at {}", configPath);
        }

        try {
            persistProxyToYaml(configPath, enabled, host, port, type, username, password, nonProxyHosts, disableSslVerification);
        } catch (IOException e) {
            log.warn("[Settings] 代理配置已生效但持久化失败: {}", e.getMessage());
            return ApiResponse.success(null); // 运行时已生效，不阻塞
        }

        return ApiResponse.success(null);
    }

    private void persistProxyToYaml(Path configPath, boolean enabled, String host, int port,
                                     String type, String username, String password, String nonProxyHosts,
                                     boolean disableSslVerification)
            throws IOException {
        Yaml yaml = new Yaml();
        Map<String, Object> config;

        // Try to read existing config, or fall back to classpath
        if (Files.exists(configPath)) {
            // 显式 UTF-8（与写入配对）：配置文件一律按 UTF-8 写
            try (java.io.Reader reader = Files.newBufferedReader(configPath, java.nio.charset.StandardCharsets.UTF_8)) {
                config = yaml.load(reader);
                if (config == null) config = new LinkedHashMap<>();
            }
        } else {
            ClassPathResource resource = new ClassPathResource("application.yml");
            if (resource.exists()) {
                try (InputStream is = resource.getInputStream()) {
                    config = yaml.load(is);
                    if (config == null) config = new LinkedHashMap<>();
                }
            } else {
                config = new LinkedHashMap<>();
            }
        }

        // 更新 proxy 部分
        Map<String, Object> proxySection = new LinkedHashMap<>();
        proxySection.put("enabled", enabled);
        proxySection.put("host", host);
        proxySection.put("port", port);
        proxySection.put("type", type);
        proxySection.put("username", username);
        proxySection.put("password", password);
        proxySection.put("non-proxy-hosts", nonProxyHosts);
        proxySection.put("disable-ssl-verification", disableSslVerification);
        config.put("proxy", proxySection);

        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        options.setIndent(2);
        options.setIndicatorIndent(0);

        Yaml dumper = new Yaml(options);
        // 显式 UTF-8，同 saveConfig：GBK FileWriter 会写坏中文，下次启动加载挂死
        try (java.io.Writer writer = Files.newBufferedWriter(configPath, java.nio.charset.StandardCharsets.UTF_8)) {
            dumper.dump(config, writer);
        }
        log.info("[Settings] Proxy config persisted to {}", configPath);
    }

    // ==================== 密钥脱敏 ====================

    /** 脱敏占位。页面原样带回时，保存接口保留文件里原来的值。 */
    static final String MASK = "******";

    /** 键名里带这些词的当成密钥（比对前去掉 - _ . 并转小写：api-key / apiKey / api_key 是一回事）。 */
    private static final List<String> SECRET_HINTS = List.of(
            "password", "passwd", "secret", "token", "apikey", "accesskey", "secretkey", "privatekey", "credential");

    /** 带这些词的不是密钥本身：上限、路径、名字、开关之类。 */
    private static final List<String> NOT_SECRET_HINTS = List.of(
            "max", "limit", "ttl", "public", "name", "path", "size", "count", "timeout", "expir", "enabled", "header");

    /** 是不是密钥类的键：只看键名，不看值。 */
    static boolean looksSecret(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replaceAll("[-_.]", "");
        for (String hint : NOT_SECRET_HINTS) {
            if (normalized.contains(hint)) {
                return false;
            }
        }
        for (String hint : SECRET_HINTS) {
            if (normalized.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    /** 一个密钥值：空值、占位符（${…}）原样返回，其余换成占位。 */
    static String maskText(String text) {
        if (text == null || text.isBlank() || text.equals(MASK) || text.trim().startsWith("${")) {
            return text;
        }
        return MASK;
    }

    /**
     * P1-8：把字符串值里的 {@code ${VAR:default}} 展开成环境变量/系统属性实际值（取不到用默认值），
     * 嵌套 Map 与 List 递归处理；原 Map 不动，返回一份新的。
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> expandPlaceholders(Map<String, Object> config) {
        if (config == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : config.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof String s) {
                out.put(entry.getKey(), expandOne(s));
            } else if (value instanceof Map<?, ?> nested) {
                out.put(entry.getKey(), expandPlaceholders((Map<String, Object>) nested));
            } else if (value instanceof List<?> list) {
                List<Object> expanded = new ArrayList<>();
                for (Object item : list) {
                    expanded.add(item instanceof String s ? expandOne(s) : item);
                }
                out.put(entry.getKey(), expanded);
            } else {
                out.put(entry.getKey(), value);
            }
        }
        return out;
    }

    private static String expandOne(String s) {
        if (s == null || !s.contains("${")) {
            return s;
        }
        // 手动配对 ${...}（支持嵌套默认值）：${VAR:default} → 环境变量 → 系统属性 → 默认值（默认值里还有占位符就递归展开）。
        // 正则的 [^}]* 会在嵌套默认值（如 ${HISI_RUNTIME_WORKDIR:${user.home}/...}）的第一个 } 处错切，这里不复用。
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            int start = s.indexOf("${", i);
            if (start < 0) {
                out.append(s, i, s.length());
                break;
            }
            out.append(s, i, start);
            int depth = 0;
            int j = start + 1;
            while (j < s.length()) {
                char c = s.charAt(j);
                if (c == '$' && j + 1 < s.length() && s.charAt(j + 1) == '{') {
                    depth++;
                    j += 2;
                    continue;
                }
                if (c == '}') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                }
                j++;
            }
            if (j >= s.length()) {
                out.append(s, start, s.length());
                break;
            }
            String token = s.substring(start + 2, j);
            int colon = token.indexOf(':');
            String key = colon < 0 ? token : token.substring(0, colon);
            String def = colon < 0 ? "" : token.substring(colon + 1);
            String value = System.getenv(key);
            if (value == null) {
                value = System.getProperty(key);
            }
            if (value == null) {
                value = expandOne(def);
            }
            out.append(value);
            i = j + 1;
        }
        return out.toString();
    }

    /** 返回给页面之前把密钥值换成占位；原 Map 不动，返回一份新的。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> maskSecrets(Map<String, Object> config) {
        if (config == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : config.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                out.put(entry.getKey(), maskSecrets((Map<String, Object>) nested));
            } else if (value instanceof List<?> list) {
                List<Object> masked = new ArrayList<>();
                for (Object item : list) {
                    masked.add(item instanceof Map<?, ?> element ? maskSecrets((Map<String, Object>) element) : item);
                }
                out.put(entry.getKey(), masked);
            } else {
                out.put(entry.getKey(), looksSecret(entry.getKey()) && value instanceof String text
                        ? maskText(text) : value);
            }
        }
        return out;
    }

    /** 保存时：页面带回的还是占位的密钥，换成 existing 里原来的值（就地改 incoming）。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> restoreMasked(Map<String, Object> incoming, Map<String, Object> existing) {
        if (incoming == null || existing == null) {
            return incoming;
        }
        for (Map.Entry<String, Object> entry : incoming.entrySet()) {
            Object value = entry.getValue();
            Object before = existing.get(entry.getKey());
            if (MASK.equals(value) && before != null) {
                entry.setValue(before);
            } else if (value instanceof Map<?, ?> && before instanceof Map<?, ?>) {
                restoreMasked((Map<String, Object>) value, (Map<String, Object>) before);
            } else if (value instanceof List<?> list && before instanceof List<?> was) {
                // 列表按位置对（同一项改了顺序就对不上了，这种剩下的占位由保存前的检查拦住）
                for (int i = 0; i < list.size() && i < was.size(); i++) {
                    if (list.get(i) instanceof Map<?, ?> item && was.get(i) instanceof Map<?, ?> old) {
                        restoreMasked((Map<String, Object>) item, (Map<String, Object>) old);
                    }
                }
            }
        }
        return incoming;
    }

    static boolean containsMask(Object node) {
        if (MASK.equals(node)) {
            return true;
        }
        if (node instanceof Map<?, ?> map) {
            return map.values().stream().anyMatch(SettingsController::containsMask);
        }
        return false;
    }

    /** 现在落盘的配置：没有外部文件时退回 jar 里的那份（和读取接口的口径一致）。读不到返回 null。 */
    private Map<String, Object> loadExisting(Path configPath) {
        try {
            Yaml yaml = new Yaml();
            if (configPath != null && Files.exists(configPath)) {
                // 显式 UTF-8（与写入配对）：配置文件一律按 UTF-8 写
                try (java.io.Reader reader = Files.newBufferedReader(configPath, java.nio.charset.StandardCharsets.UTF_8)) {
                    return yaml.load(reader);
                }
            }
            ClassPathResource resource = new ClassPathResource("application.yml");
            if (resource.exists()) {
                try (InputStream in = resource.getInputStream()) {
                    return yaml.load(in);
                }
            }
        } catch (Exception e) {
            log.warn("[Settings] 读取现有配置失败: {}", e.getMessage());
        }
        return null;
    }
}
