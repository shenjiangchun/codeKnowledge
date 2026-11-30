package com.huawei.hisi.skill;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 技能单一事实源：扫描 {@code classpath:pi-skills/<name>/SKILL.md}，解析 frontmatter
 * （分隔规则与 pi 的 frontmatter.js 一致：去 BOM、CRLF→LF、必须以 {@code ---} 开头、
 * 到第一个 {@code \n---} 结束），供技能市场、安装器与启动校验共用。
 *
 * <p>frontmatter 约定（对齐 Anthropic Agent Skills 规范的最小集）：{@code name}
 * 与目录名一致、{@code description} 必填且 ≤1024 字符（pi 的加载约束），
 * {@code metadata} 承载 version / category / tags 等展示字段（pi 忽略未知字段）。
 */
@Component
public class SkillCatalog {

    private static final Logger log = LoggerFactory.getLogger(SkillCatalog.class);

    private static final String LOCATION_PATTERN = "classpath:pi-skills/*/SKILL.md";

    private final Map<String, SkillMeta> skills = new LinkedHashMap<>();

    /** 单个技能的元数据。 */
    public record SkillMeta(String name, String description, Map<String, Object> metadata) {
    }

    public SkillCatalog() {
        load();
    }

    private void load() {
        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        try {
            Resource[] resources = resolver.getResources(LOCATION_PATTERN);
            for (Resource resource : resources) {
                String dir = dirName(resource);
                String text = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> fm = parseFrontmatter(text);
                if (fm == null) {
                    log.error("[SkillCatalog] {} 缺少 frontmatter，跳过", resource.getDescription());
                    continue;
                }
                String name = dir; // 目录名是权威（pi 的加载键），frontmatter.name 只做一致性校验
                Object fmName = fm.get("name");
                if (fmName != null && !dir.equals(String.valueOf(fmName))) {
                    log.warn("[SkillCatalog] {} 的 frontmatter.name={} 与目录名不一致", dir, fmName);
                }
                String description = fm.get("description") instanceof String d ? d : "";
                if (description.isBlank()) {
                    log.error("[SkillCatalog] {} 缺少 description，pi 不会加载该技能", dir);
                    continue;
                }
                if (description.length() > 1024) {
                    log.warn("[SkillCatalog] {} 的 description 超过 1024 字符，pi 只告警但仍加载", dir);
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> metadata = fm.get("metadata") instanceof Map<?, ?> m
                        ? new LinkedHashMap<>((Map<String, Object>) m) : Map.of();
                skills.put(name, new SkillMeta(name, description, metadata));
            }
            log.info("[SkillCatalog] 加载技能 {} 个：{}", skills.size(), skills.keySet());
        } catch (Exception e) {
            log.error("[SkillCatalog] 扫描失败（技能市场与启动校验将空转）: {}", e.getMessage());
        }
    }

    /** 技能内容全文（市场安装用）。 */
    public String contentOf(String name) {
        String path = "pi-skills/" + name + "/SKILL.md";
        try {
            Resource resource = new PathMatchingResourcePatternResolver().getResource("classpath:" + path);
            if (resource.exists()) {
                return new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception ignored) {
            // fall through
        }
        return null;
    }

    public Map<String, SkillMeta> all() {
        return Map.copyOf(skills);
    }

    public SkillMeta get(String name) {
        return skills.get(name);
    }

    /** 展示分类（metadata.category，缺省 other）；五分类见前端 SkillCategory。 */
    public String categoryOf(String name) {
        SkillMeta meta = skills.get(name);
        if (meta == null) return "other";
        Object cat = meta.metadata().get("category");
        return cat instanceof String s && !s.isBlank() ? s : "other";
    }

    /** 与 pi frontmatter.js 一致的切分：去 BOM、CRLF→LF、首个 \n--- 结束。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> parseFrontmatter(String text) {
        if (text == null) return null;
        String s = text;
        if (s.startsWith("\uFEFF")) s = s.substring(1);
        s = s.replace("\r\n", "\n");
        if (!s.startsWith("---\n")) return null;
        int end = s.indexOf("\n---", 4);
        if (end < 0) return null;
        String block = s.substring(4, end);
        try {
            LoaderOptions options = new LoaderOptions();
            Object loaded = new Yaml(new SafeConstructor(options)).load(block);
            if (loaded instanceof Map<?, ?> m) {
                Map<String, Object> out = new LinkedHashMap<>();
                m.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String dirName(Resource resource) {
        try {
            String url = resource.getURL().getPath();
            String marker = "/pi-skills/";
            int start = url.lastIndexOf(marker);
            if (start >= 0) {
                String rest = url.substring(start + marker.length());
                return rest.substring(0, rest.indexOf('/'));
            }
        } catch (Exception ignored) {
            // fall through
        }
        return resource.getFilename();
    }
}
