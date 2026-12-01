package com.huawei.hisi.workbench.intranet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.workbench.intranet.config.IntranetPlatformProperties;
import com.huawei.hisi.workbench.intranet.model.IntranetIssue;
import com.huawei.hisi.workbench.model.WorkbenchItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 注册表契约回归：自动发现、开关过滤、自检结果、拉取聚合与单平台失败隔离。
 */
class IntranetPlatformRegistryTest {

    private static final ObjectMapper OM = new ObjectMapper();

    /** 可编程适配器:开关与返回内容可控。 */
    static class FakeAdapter extends AbstractIntranetPlatformAdapter {
        private final String key;
        private final boolean testOk;
        private final boolean throwOnSync;
        private final List<IntranetIssue> issues;

        FakeAdapter(IntranetPlatformProperties properties, String key, boolean testOk,
                    boolean throwOnSync, List<IntranetIssue> issues) {
            super(properties, OM);
            this.key = key;
            this.testOk = testOk;
            this.throwOnSync = throwOnSync;
            this.issues = issues;
        }

        @Override
        public String platformKey() {
            return key;
        }

        @Override
        public String displayName() {
            return key;
        }

        @Override
        public List<IntranetIssue> fetchIssues() {
            if (throwOnSync) {
                throw new IllegalStateException("模拟平台故障");
            }
            return issues;
        }

        @Override
        public boolean testConnection() {
            return testOk;
        }
    }

    private static IntranetPlatformProperties props(String key, boolean enabled) {
        IntranetPlatformProperties p = new IntranetPlatformProperties();
        p.setEnabled(true);
        IntranetPlatformProperties.Platform cfg = new IntranetPlatformProperties.Platform();
        cfg.setEnabled(enabled);
        p.getPlatforms().put(key, cfg);
        return p;
    }

    private static IntranetIssue issue(String platformKey, String externalId) {
        return IntranetIssue.builder().platformKey(platformKey).externalId(externalId)
                .projectPath("p").title("t").build();
    }

    @Test
    @DisplayName("byKey:已注册/未注册")
    void byKey() {
        IntranetPlatformRegistry registry = new IntranetPlatformRegistry(List.of(
                new FakeAdapter(props("a", true), "a", true, false, List.of())));
        assertThat(registry.byKey("a")).isPresent();
        assertThat(registry.byKey("zzz")).isEmpty();
    }

    @Test
    @DisplayName("enabledAdapters 只含启用的平台")
    void enabledAdapters_filter() {
        IntranetPlatformRegistry registry = new IntranetPlatformRegistry(List.of(
                new FakeAdapter(props("on", true), "on", true, false, List.of()),
                new FakeAdapter(props("off", false), "off", false, false, List.of())));
        assertThat(registry.enabledAdapters()).extracting(IntranetPlatformAdapter::platformKey)
                .containsExactly("on");
        assertThat(registry.allAdapters()).hasSize(2);
    }

    @Test
    @DisplayName("testConnection:未注册/未启用/成功 三态")
    void testConnection_states() {
        IntranetPlatformRegistry registry = new IntranetPlatformRegistry(List.of(
                new FakeAdapter(props("ok", true), "ok", true, false, List.of()),
                new FakeAdapter(props("off", false), "off", false, false, List.of())));
        assertThat(registry.testConnection("missing").ok()).isFalse();
        assertThat(registry.testConnection("missing").message()).contains("未注册");
        assertThat(registry.testConnection("off").message()).contains("未启用");
        assertThat(registry.testConnection("ok").ok()).isTrue();
    }

    @Test
    @DisplayName("pullAll:聚合启用平台,单平台故障不阻断其它平台")
    void pullAll_aggregatesAndIsolatesFailures() {
        IntranetPlatformRegistry registry = new IntranetPlatformRegistry(List.of(
                new FakeAdapter(props("a", true), "a", true, false, List.of(issue("a", "e1"))),
                new FakeAdapter(props("broken", true), "broken", false, true, List.of(issue("broken", "e2"))),
                new FakeAdapter(props("b", true), "b", true, false, List.of(issue("b", "e3")))));
        List<WorkbenchItem> items = registry.pullAll();
        assertThat(items).hasSize(2);
        assertThat(items).extracting(WorkbenchItem::getItemKey)
                .allMatch(k -> k.startsWith("intranet:a:") || k.startsWith("intranet:b:"));
    }
}
