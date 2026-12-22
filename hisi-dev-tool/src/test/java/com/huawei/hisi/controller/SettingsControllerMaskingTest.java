package com.huawei.hisi.controller;

import com.huawei.hisi.config.ProxyConfig;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.piagent.PiAgentProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 服务配置接口的密钥脱敏（2026-12-15）：返回给页面的密钥换成占位；页面原样带回时保存沿用原值。
 * 这里只测不落盘的部分——真正写文件的那两个接口不在单测里跑（没有外部配置文件时它们会写到用户的 home 目录）。
 */
class SettingsControllerMaskingTest {

    private Map<String, Object> map(Object... pairs) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], pairs[i + 1]);
        }
        return out;
    }

    @Test
    @DisplayName("密钥类的键按名字认：password / api-key / apiKey / secret；上限、路径、开关、名字不算")
    void secretKeysAreRecognisedByName() {
        for (String key : List.of("password", "neo4j.password", "api-key", "apiKey", "api_key",
                "jwt.secret", "hisi.security.secret-key", "anthropic.api-key", "embedding.accessKey", "private-key")) {
            assertTrue(SettingsController.looksSecret(key), key);
        }
        for (String key : List.of("uri", "host", "max-tokens", "maxTokens", "token-path", "publicKey", "tokenName",
                "secret-enabled", "password-size", "credential-path", "url", "model", "timeout", "")) {
            assertFalse(SettingsController.looksSecret(key), key);
        }
        assertFalse(SettingsController.looksSecret(null));
    }

    @Test
    @DisplayName("空值、${…} 占位符原样返回，其余换成占位")
    void maskTextKeepsPlaceholders() {
        assertEquals(SettingsController.MASK, SettingsController.maskText("real-secret"));
        assertEquals("", SettingsController.maskText(""));
        assertNull(SettingsController.maskText(null));
        assertEquals("${NEO4J_PASSWORD:}", SettingsController.maskText("${NEO4J_PASSWORD:}"));
        assertEquals(SettingsController.MASK, SettingsController.maskText(SettingsController.MASK));
    }

    @Test
    @DisplayName("整份配置脱敏：嵌套、列表里的都处理；非字符串不动；原 Map 不被修改")
    void wholeConfigIsMaskedWithoutMutatingTheOriginal() {
        Map<String, Object> config = map(
                "neo4j", map("password", "real-password", "uri", "bolt://localhost:7687"),
                "spring", map("ai", map("openai", map("api-key", "sk-real"))),
                "llm", map("max-tokens", 4096, "enabled", true),
                "servers", new ArrayList<>(List.of(map("name", "a", "token", "tk-1"), map("name", "b"))),
                "jwt", map("secret", "${JWT_SECRET:}"));

        @SuppressWarnings("unchecked")
        Map<String, Object> masked = SettingsController.maskSecrets(config);

        assertEquals(SettingsController.MASK, ((Map<?, ?>) masked.get("neo4j")).get("password"));
        assertEquals("bolt://localhost:7687", ((Map<?, ?>) masked.get("neo4j")).get("uri"));
        assertEquals(SettingsController.MASK,
                ((Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) masked.get("spring")).get("ai")).get("openai")).get("api-key"));
        assertEquals(4096, ((Map<?, ?>) masked.get("llm")).get("max-tokens"));
        assertEquals(true, ((Map<?, ?>) masked.get("llm")).get("enabled"));
        List<?> servers = (List<?>) masked.get("servers");
        assertEquals(SettingsController.MASK, ((Map<?, ?>) servers.get(0)).get("token"));
        assertEquals("a", ((Map<?, ?>) servers.get(0)).get("name"));
        assertEquals("${JWT_SECRET:}", ((Map<?, ?>) masked.get("jwt")).get("secret"));
        assertEquals("real-password", ((Map<?, ?>) config.get("neo4j")).get("password"), "原 Map 不动");
        assertNull(SettingsController.maskSecrets(null));
    }

    @Test
    @DisplayName("保存时把带回的占位还原成原值；用户真改了的保留新值；列表里按位置对")
    void maskedPlaceholdersAreRestoredOnSave() {
        Map<String, Object> incoming = map(
                "neo4j", map("password", SettingsController.MASK, "uri", "bolt://new:7687"),
                "spring", map("ai", map("openai", map("api-key", "sk-typed-by-user"))),
                "servers", new ArrayList<>(List.of(map("token", SettingsController.MASK))));
        Map<String, Object> existing = map(
                "neo4j", map("password", "real-password", "uri", "bolt://old:7687"),
                "spring", map("ai", map("openai", map("api-key", "sk-old"))),
                "servers", List.of(map("token", "tk-1")));

        SettingsController.restoreMasked(incoming, existing);

        assertEquals("real-password", ((Map<?, ?>) incoming.get("neo4j")).get("password"), "占位还原成原值");
        assertEquals("bolt://new:7687", ((Map<?, ?>) incoming.get("neo4j")).get("uri"), "用户改了的保留");
        assertEquals("sk-typed-by-user",
                ((Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) incoming.get("spring")).get("ai")).get("openai")).get("api-key"));
        assertEquals("tk-1", ((Map<?, ?>) ((List<?>) incoming.get("servers")).get(0)).get("token"), "列表里的也还原");
        assertFalse(SettingsController.containsMask(incoming));

        Map<String, Object> orphan = map("neo4j", map("password", SettingsController.MASK));
        SettingsController.restoreMasked(orphan, map("neo4j", map("uri", "x")));
        assertTrue(SettingsController.containsMask(orphan), "对不上原值的占位还原不了——保存接口据此拒绝，不会把占位写进文件");

        Map<String, Object> clean = map("neo4j", map("password", "typed"));
        SettingsController.restoreMasked(clean, null);
        assertEquals("typed", ((Map<?, ?>) clean.get("neo4j")).get("password"), "读不到现有配置时原样返回");
        assertFalse(SettingsController.containsMask(clean));
        assertTrue(SettingsController.containsMask(map("a", map("b", SettingsController.MASK))));
    }

    @Test
    @DisplayName("代理设置读出来时密码是占位；空密码原样")
    void proxyPasswordIsMaskedWhenRead() {
        ProxyConfig proxyConfig = new ProxyConfig();
        proxyConfig.setPassword("proxy-secret");
        proxyConfig.setHost("proxy.example");
        SettingsController controller = new SettingsController(proxyConfig, new MockEnvironment(), new PiAgentProperties());

        ApiResponse<ProxyConfig.ProxySettings> settings = controller.getProxySettings();

        assertEquals(200, settings.getCode());
        assertEquals(SettingsController.MASK, settings.getData().password());
        assertEquals("proxy.example", settings.getData().host());

        proxyConfig.setPassword("");
        assertEquals("", controller.getProxySettings().getData().password());
    }
}
