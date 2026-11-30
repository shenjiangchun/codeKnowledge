package com.huawei.hisi.skill;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SkillCatalog")
class SkillCatalogTest {

    @Test
    @DisplayName("frontmatter 切分与 pi 的规则一致：去 BOM/CRLF、--- 包围")
    void parseFrontmatterRules() {
        Map<String, Object> fm = SkillCatalog.parseFrontmatter(
                "\uFEFF---\r\nname: x\r\ndescription: 描述\r\n---\r\n正文");
        assertThat(fm.get("name")).isEqualTo("x");
        assertThat(fm.get("description")).isEqualTo("描述");
        assertThat(SkillCatalog.parseFrontmatter("no frontmatter")).isNull();
    }

    @Test
    @DisplayName("目录扫描：14 个技能全量加载，name=目录名，description 非空")
    void loadsAllSkills() {
        SkillCatalog catalog = new SkillCatalog();
        assertThat(catalog.all()).hasSize(14);
        SkillCatalog.SkillMeta fix = catalog.get("fix-proposal");
        assertThat(fix).isNotNull();
        assertThat(fix.description()).isNotBlank();
        assertThat(catalog.contentOf("fix-proposal")).contains("# 修复方案生成");
        // 分类落在前端五分类枚举内
        for (String name : catalog.all().keySet()) {
            assertThat(catalog.categoryOf(name)).isIn("diagnosis", "analysis", "generation", "operation", "other");
        }
    }
}
