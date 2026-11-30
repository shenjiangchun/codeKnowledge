package com.huawei.hisi.controller;

import com.huawei.hisi.skill.SkillCatalog;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * 技能市场控制器——目录由 {@link SkillCatalog}（classpath:pi-skills 的 SKILL.md 单一
 * 事实源）驱动；安装写「目录 + SKILL.md」（对齐 Agent Skills 规范），不再是扁平 .md。
 *
 * <p>历史硬编码清单（MCP 工具、两个 hook、10 条无正文的占位技能）已下架：市场只列
 * 有真实正文的技能；分类限定在前端五分类（diagnosis/analysis/generation/operation/other）。
 */
@RestController
@RequestMapping("/api/skill-market")
public class SkillMarketController {

    private final SkillCatalog catalog;

    public SkillMarketController(SkillCatalog catalog) {
        this.catalog = catalog;
    }

    /** 获取技能列表。 */
    @GetMapping("/list")
    public ResponseEntity<Map<String, Object>> getSkillList(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String search) {

        List<Map<String, Object>> skills = new ArrayList<>();
        for (SkillCatalog.SkillMeta meta : catalog.all().values()) {
            skills.add(skillView(meta));
        }

        if (category != null && !category.isEmpty() && !category.equals("all")) {
            skills = skills.stream().filter(s -> category.equals(s.get("category"))).toList();
        }
        if (search != null && !search.isEmpty()) {
            String lower = search.toLowerCase();
            skills = skills.stream()
                .filter(s -> String.valueOf(s.get("name")).toLowerCase().contains(lower)
                        || String.valueOf(s.get("description")).toLowerCase().contains(lower))
                .toList();
        }

        Map<String, Integer> categoryStats = new HashMap<>();
        for (String c : List.of("diagnosis", "analysis", "generation", "operation", "other")) {
            categoryStats.put(c, 0);
        }
        for (Map<String, Object> skill : skills) {
            String cat = String.valueOf(skill.get("category"));
            categoryStats.merge(cat, 1, Integer::sum);
        }

        Map<String, Object> response = new HashMap<>();
        response.put("skills", skills);
        response.put("total", skills.size());
        response.put("categoryStats", categoryStats);
        return ResponseEntity.ok(response);
    }

    /** 获取项目技能状态。 */
    @GetMapping("/project-status")
    public ResponseEntity<List<Map<String, Object>>> getProjectStatus(
            @RequestParam String projectDir) {
        List<Map<String, Object>> status = new ArrayList<>();
        for (String name : catalog.all().keySet()) {
            boolean installed = Files.exists(Paths.get(projectDir).resolve(".claude/skills/" + name + "/SKILL.md"));
            Map<String, Object> row = new HashMap<>();
            row.put("skillId", name);
            row.put("skillName", name);
            row.put("status", installed ? "installed" : "not_installed");
            row.put("installedVersion", installed ? versionOf(name) : null);
            status.add(row);
        }
        return ResponseEntity.ok(status);
    }

    /** 获取技能详情。 */
    @GetMapping("/detail/{id}")
    public ResponseEntity<Map<String, Object>> getSkillDetail(@PathVariable String id) {
        SkillCatalog.SkillMeta meta = catalog.get(id);
        if (meta == null) {
            Map<String, Object> err = new HashMap<>();
            err.put("id", id);
            err.put("name", id);
            err.put("usage", "技能不存在");
            err.put("examples", List.of());
            return ResponseEntity.ok(err);
        }
        Map<String, Object> detail = new HashMap<>();
        detail.put("id", meta.name());
        detail.put("name", meta.name());
        detail.put("usage", meta.description());
        detail.put("triggerKeywords", meta.metadata().getOrDefault("tags", List.of()));
        detail.put("examples", List.of());
        return ResponseEntity.ok(detail);
    }

    /** 安装技能：写 .claude/skills/<name>/SKILL.md（目录形式）。 */
    @PostMapping("/install")
    public ResponseEntity<Map<String, Object>> installSkill(@RequestBody Map<String, Object> request) {
        String skillId = (String) request.get("skillId");
        String projectDir = (String) request.get("projectDir");
        Map<String, Object> result = new HashMap<>();
        try {
            String content = catalog.contentOf(skillId);
            if (content == null) {
                result.put("success", false);
                result.put("message", "技能不存在: " + skillId);
                return ResponseEntity.ok(result);
            }
            Path projectPath = Paths.get(projectDir);
            if (!Files.exists(projectPath)) {
                result.put("success", false);
                result.put("message", "项目目录不存在");
                return ResponseEntity.ok(result);
            }
            Path skillDir = projectPath.resolve(".claude/skills/" + skillId);
            Files.createDirectories(skillDir);
            Path skillFile = skillDir.resolve("SKILL.md");
            Files.writeString(skillFile, content);
            result.put("success", true);
            result.put("message", "技能安装成功");
            result.put("installPath", skillFile.toString());
        } catch (Exception e) {
            result.put("success", false);
            result.put("message", "安装失败: " + e.getMessage());
        }
        return ResponseEntity.ok(result);
    }

    /** 卸载技能。 */
    @PostMapping("/uninstall")
    public ResponseEntity<Map<String, Object>> uninstallSkill(@RequestBody Map<String, Object> request) {
        String skillId = (String) request.get("skillId");
        String projectDir = (String) request.get("projectDir");
        Map<String, Object> result = new HashMap<>();
        try {
            Path skillFile = Paths.get(projectDir).resolve(".claude/skills/" + skillId + "/SKILL.md");
            if (Files.exists(skillFile)) {
                Files.delete(skillFile);
                result.put("success", true);
                result.put("message", "技能卸载成功");
            } else {
                result.put("success", false);
                result.put("message", "技能文件不存在");
            }
        } catch (Exception e) {
            result.put("success", false);
            result.put("message", "卸载失败: " + e.getMessage());
        }
        return ResponseEntity.ok(result);
    }

    /** 检查更新：目前返回空列表。 */
    @GetMapping("/check-updates")
    public ResponseEntity<List<Map<String, Object>>> checkUpdates(@RequestParam String projectDir) {
        return ResponseEntity.ok(new ArrayList<>());
    }

    /** 更新技能：更新等同于重新安装。 */
    @PostMapping("/update")
    public ResponseEntity<Map<String, Object>> updateSkill(@RequestBody Map<String, Object> request) {
        return installSkill(request);
    }

    // ========== Helpers ==========

    private Map<String, Object> skillView(SkillCatalog.SkillMeta meta) {
        Map<String, Object> skill = new HashMap<>();
        skill.put("id", meta.name());
        skill.put("name", meta.name());
        skill.put("category", catalog.categoryOf(meta.name()));
        skill.put("description", meta.description());
        skill.put("tags", meta.metadata().getOrDefault("tags", List.of()));
        skill.put("version", meta.metadata().getOrDefault("version", "1.0.0"));
        skill.put("isOfficial", true);
        skill.put("files", List.of(Map.of(
                "name", meta.name() + "/SKILL.md", "type", "prompt",
                "description", "技能提示文件")));
        return skill;
    }

    private String versionOf(String name) {
        SkillCatalog.SkillMeta meta = catalog.get(name);
        if (meta == null) return null;
        Object v = meta.metadata().get("version");
        return v == null ? "1.0.0" : String.valueOf(v);
    }
}
