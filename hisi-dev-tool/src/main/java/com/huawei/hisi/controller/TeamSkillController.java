package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.SkillRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 团队技能库（v7.0 M4.1）：列表登录可见；建/改/删仅管理员（AdminOnlyInterceptor 兜底）。
 * 技能名唯一；内容更新版本 +1；agent 经 team_agent.skills JSON 绑定技能名（AgentController 既有字段）。
 * 与既有个人技能目录（/api/skills/**，GET-only）为不同域，互不干扰。
 */
@RestController
@RequestMapping("/api/team/skills")
@RequiredArgsConstructor
public class TeamSkillController {

    private final SkillRepository skillRepository;

    @GetMapping
    public ApiResponse<List<SkillRepository.Skill>> list() {
        return ApiResponse.success(skillRepository.findAll());
    }

    @PostMapping
    public ApiResponse<SkillRepository.Skill> create(@RequestBody Map<String, Object> body) {
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<SkillRepository.Skill>builder().code(400).message("技能名不能为空").build();
        }
        if (skillRepository.findByName(name.trim()).isPresent()) {
            return ApiResponse.<SkillRepository.Skill>builder().code(409).message("技能名已存在").build();
        }
        return ApiResponse.success(skillRepository.create(name.trim(),
                str(body.get("description")), str(body.get("content")),
                str(body.get("createdBy"))));
    }

    @PutMapping("/{id}")
    public ApiResponse<SkillRepository.Skill> update(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        if (skillRepository.findById(id).isEmpty()) {
            return ApiResponse.<SkillRepository.Skill>builder().code(404).message("技能不存在").build();
        }
        boolean ok = skillRepository.update(id, str(body.get("description")), str(body.get("content")));
        return ok ? ApiResponse.success(skillRepository.findById(id).orElseThrow())
                : ApiResponse.<SkillRepository.Skill>builder().code(404).message("技能不存在").build();
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        return skillRepository.delete(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("技能不存在").build();
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
