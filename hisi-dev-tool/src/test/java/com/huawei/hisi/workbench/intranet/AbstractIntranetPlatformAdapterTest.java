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
 * 抽象基类契约回归：itemKey 约定、severity/confidence 归一化、默认映射、开关语义。
 */
class AbstractIntranetPlatformAdapterTest {

    private static final ObjectMapper OM = new ObjectMapper();

    /** 测试用子类：真实子类的写法样板。 */
    static class FakeAdapter extends AbstractIntranetPlatformAdapter {
        private final List<IntranetIssue> issues;

        FakeAdapter(IntranetPlatformProperties properties, List<IntranetIssue> issues) {
            super(properties, OM);
            this.issues = issues;
        }

        @Override
        public String platformKey() {
            return "fake";
        }

        @Override
        public String displayName() {
            return "测试平台";
        }

        @Override
        public List<IntranetIssue> fetchIssues() {
            return issues;
        }

        @Override
        public boolean testConnection() {
            return true;
        }
    }

    private static IntranetPlatformProperties props(boolean global, boolean platform) {
        IntranetPlatformProperties p = new IntranetPlatformProperties();
        p.setEnabled(global);
        IntranetPlatformProperties.Platform cfg = new IntranetPlatformProperties.Platform();
        cfg.setEnabled(platform);
        cfg.setDisplayName("测试平台");
        p.getPlatforms().put("fake", cfg);
        return p;
    }

    private static IntranetIssue issue(String externalId, String project) {
        return IntranetIssue.builder()
                .platformKey("fake")
                .externalId(externalId)
                .projectPath(project)
                .title("t")
                .severity("HIGH")
                .build();
    }

    @Test
    @DisplayName("itemKey:前缀约定 + 反斜杠归一 + sha16 稳定")
    void itemKey_conventionAndStability() {
        FakeAdapter adapter = new FakeAdapter(props(true, true), List.of());
        String key1 = adapter.itemKeyOf("D:\\proj\\x", "ext-1");
        String key2 = adapter.itemKeyOf("D:/proj/x", "ext-1");
        String key3 = adapter.itemKeyOf("D:/proj/x", "ext-2");

        assertThat(key1).startsWith("intranet:fake:D:/proj/x:");
        assertThat(key1).hasSize("intranet:fake:D:/proj/x:".length() + 16);
        assertThat(key1).isEqualTo(key2);          // 分隔符归一后同 key
        assertThat(key1).isNotEqualTo(key3);       // 不同 externalId 不同 key
    }

    @Test
    @DisplayName("severity/confidence 归一化")
    void normalization() {
        FakeAdapter adapter = new FakeAdapter(props(true, true), List.of());
        assertThat(adapter.normalizeSeverity("P0")).isEqualTo("P0");
        assertThat(adapter.normalizeSeverity("CRITICAL")).isEqualTo("P0");
        assertThat(adapter.normalizeSeverity("严重")).isEqualTo("P0");
        assertThat(adapter.normalizeSeverity("HIGH")).isEqualTo("P1");
        assertThat(adapter.normalizeSeverity("LOW")).isEqualTo("P2");
        assertThat(adapter.normalizeSeverity(null)).isEqualTo("P2");
        assertThat(adapter.normalizeConfidence("high")).isEqualTo("high");
        assertThat(adapter.normalizeConfidence("低")).isEqualTo("low");
        assertThat(adapter.normalizeConfidence(null)).isEqualTo("medium");
    }

    @Test
    @DisplayName("默认映射:source=intranet、status=NEW、sourceRefJson 带平台归属")
    void toWorkbenchItem_defaultMapping() {
        FakeAdapter adapter = new FakeAdapter(props(true, true), List.of());
        WorkbenchItem item = adapter.toWorkbenchItem(issue("ext-9", "C:\\p"));

        assertThat(item.getSource()).isEqualTo(WorkbenchItem.SOURCE_INTRANET);
        assertThat(item.getStatus()).isEqualTo(WorkbenchItem.STATUS_NEW);
        assertThat(item.getProjectPath()).isEqualTo("C:/p");
        assertThat(item.getSourceRefJson()).contains("\"platformKey\":\"fake\"").contains("\"externalId\":\"ext-9\"");
        assertThat(item.getSeverity()).isEqualTo("P1"); // HIGH → P1
    }

    @Test
    @DisplayName("开关语义:全局关或平台关时 sync 返回空")
    void sync_respectsSwitches() {
        FakeAdapter enabled = new FakeAdapter(props(true, true), List.of(issue("a", "p")));
        FakeAdapter globalOff = new FakeAdapter(props(false, true), List.of(issue("a", "p")));
        FakeAdapter platformOff = new FakeAdapter(props(true, false), List.of(issue("a", "p")));

        assertThat(enabled.sync()).hasSize(1);
        assertThat(globalOff.sync()).isEmpty();
        assertThat(platformOff.sync()).isEmpty();
    }
}
