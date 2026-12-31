package com.huawei.hisi.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.AgentRepository;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.piagent.PiAgentProperties;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * agent 配置（v7.0 M2.2）：指令/模型/技能绑定/Access/并发上限/运行时绑定。
 * 权限（design §5 @agent）：成员→自己名下；负责人→项目内任何（PROJECT 可见性覆盖）；
 * root→全部。写操作仅 owner 或 root；拦截器放行登录态后此处裁决。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/agents")
@RequiredArgsConstructor
public class AgentController {

    private final AgentRepository agentRepository;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final RuntimeRepository runtimeRepository;

    /**
     * 平台可用模型（2026-12-31 内网缺陷 D9）：agent.model 允许留空（走平台默认 piagent.model-id）
     * 或填平台已配置的模型（piagent.model-id / piagent.fallback.models）。其它值创建/修改即 400，避免「建得出来跑不了」。
     * 注意：实际执行模型目前由 piagent.model-id / 回退链决定（P9 已核实 agent.model 未接入链路），这里只做入口校验。
     */
    @Autowired(required = false)
    private PiAgentProperties piAgentProperties;
    @Value("${piagent.model-id:}")
    private String defaultModelId = "";

    private String usernameOf(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        return ctx == null ? null : ctx.username();
    }

    private boolean isAdmin(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        return ctx != null && ctx.isAdmin();
    }

    @GetMapping
    public ApiResponse<List<AgentRepository.Agent>> list(HttpServletRequest request) {
        String username = usernameOf(request);
        if (username == null) {
            return ApiResponse.<List<AgentRepository.Agent>>builder().code(401).message("请先登录").build();
        }
        if (isAdmin(request)) {
            return ApiResponse.success(agentRepository.findAll());
        }
        Long userId = userRepository.findByUsername(username)
                .map(UserRepository.UserWithPassword::id).orElse(null);
        return ApiResponse.success(agentRepository.listVisibleTo(username, userId));
    }

    @PostMapping
    public ApiResponse<AgentRepository.Agent> create(HttpServletRequest request,
                                                     @RequestBody Map<String, Object> body) {
        String username = usernameOf(request);
        if (username == null) {
            return ApiResponse.<AgentRepository.Agent>builder().code(401).message("请先登录").build();
        }
        String name = str(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<AgentRepository.Agent>builder().code(400).message("agent 名不能为空").build();
        }
        String access = str(body.get("access"));
        if (access == null || !List.of("OWNER", "PROJECT", "TEAM").contains(access)) {
            return ApiResponse.<AgentRepository.Agent>builder().code(400).message("access 只允许 OWNER/PROJECT/TEAM").build();
        }
        String modelRaw = str(body.get("model"));
        String modelProblem = validateModel(modelRaw);
        if (modelProblem != null) {
            return ApiResponse.<AgentRepository.Agent>builder().code(400).message(modelProblem).build();
        }
        String model = (modelRaw == null || modelRaw.trim().isEmpty()) ? null : modelRaw.trim();
        String skills = toJson(body.get("skills"));
        Long runtimeId = body.get("runtimeId") == null ? null
                : Long.parseLong(String.valueOf(body.get("runtimeId")));
        int maxConcurrent = body.get("maxConcurrent") instanceof Number n ? Math.max(1, n.intValue()) : 1;
        AgentRepository.Agent agent = agentRepository.create(username, name.trim(),
                str(body.get("instructions")), model, skills, access, runtimeId, maxConcurrent);
        // 新建时一并落插件名单（v7.0 体验补全）：此前表单里选了插件却被静默丢弃，只能建完再单独绑一次
        if (body.get("plugins") != null) {
            agentRepository.setPlugins(agent.id(), toJson(body.get("plugins")));
        }
        return ApiResponse.success(agent);
    }

    @PutMapping("/{id}")
    public ApiResponse<AgentRepository.Agent> update(HttpServletRequest request, @PathVariable Long id,
                                                     @RequestBody Map<String, Object> body) {
        String username = usernameOf(request);
        AgentRepository.Agent existing = agentRepository.findById(id).orElse(null);
        if (existing == null) {
            return ApiResponse.<AgentRepository.Agent>builder().code(404).message("agent 不存在").build();
        }
        if (!isAdmin(request) && !existing.owner().equals(username)) {
            return ApiResponse.<AgentRepository.Agent>builder().code(403).message("仅 agent 所有者可修改").build();
        }
        String access = str(body.get("access"));
        if (access != null && !List.of("OWNER", "PROJECT", "TEAM").contains(access)) {
            return ApiResponse.<AgentRepository.Agent>builder().code(400).message("access 只允许 OWNER/PROJECT/TEAM").build();
        }
        // runtimeId：缺省 = 不改；空串 = 改回平台内置运行时（v7.0 体验补全，原先空串会 500）
        Long runtimeId = existing.runtimeId();
        if (body.get("runtimeId") != null) {
            String raw = String.valueOf(body.get("runtimeId")).trim();
            if (!raw.isEmpty()) {
                try {
                    runtimeId = Long.valueOf(raw);
                } catch (NumberFormatException e) {
                    return ApiResponse.<AgentRepository.Agent>builder().code(400).message("runtimeId 不是合法 id").build();
                }
            } else {
                runtimeId = null;
            }
        }
        String modelRaw = str(body.get("model"));
        String modelProblem = validateModel(modelRaw);
        if (modelProblem != null) {
            return ApiResponse.<AgentRepository.Agent>builder().code(400).message(modelProblem).build();
        }
        String nextModel;
        if (modelRaw == null) {
            nextModel = existing.model();
        } else {
            nextModel = modelRaw.trim().isEmpty() ? null : modelRaw.trim();
        }
        agentRepository.update(id,
                str(body.get("name")) == null ? existing.name() : str(body.get("name")).trim(),
                str(body.get("instructions")) == null ? existing.instructions() : str(body.get("instructions")),
                nextModel,
                body.get("skills") == null ? existing.skills() : toJson(body.get("skills")),
                access == null ? existing.access() : access,
                runtimeId,
                body.get("maxConcurrent") instanceof Number n ? Math.max(1, n.intValue()) : existing.maxConcurrent());
        return ApiResponse.success(agentRepository.findById(id).orElseThrow());
    }

    /** 删除 agent：它名下还在排队的任务一并取消——没有人会来认领它们了。已被认领或在跑的不碰。返回取消的条数。 */
    @DeleteMapping("/{id}")
    public ApiResponse<Map<String, Object>> delete(HttpServletRequest request, @PathVariable Long id) {
        String username = usernameOf(request);
        AgentRepository.Agent existing = agentRepository.findById(id).orElse(null);
        if (existing == null) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("agent 不存在").build();
        }
        if (!isAdmin(request) && !existing.owner().equals(username)) {
            return ApiResponse.<Map<String, Object>>builder().code(403).message("仅 agent 所有者可删除").build();
        }
        agentRepository.delete(id);
        // 2026-12-21：以前只删 agent，它名下排队中的任务一直挂着——研究环境里 3 条任务排了 4 天，
        // 卡片上写着「智能体已不存在…可以取消」等人来点（docs/23 §8.6）。现在删除时直接取消，启动时再兜一次底
        // （在这之前删掉智能体留下的，见 OrphanTaskJanitor）
        int cancelledTasks = runtimeRepository.cancelQueuedOfAgent(id, RuntimeRepository.ORPHAN_TASK_REASON);
        if (cancelledTasks > 0) {
            log.info("[TeamAgent] agent {}（{}）已删除，名下排队中的任务取消 {} 条", id, existing.name(), cancelledTasks);
        }
        return ApiResponse.success(Map.of("cancelledTasks", cancelledTasks));
    }

    /** 插件绑定（v7.0 M5.5）：agent 所有者/管理员绑定插件名单（运行时按启用状态加载）。 */
    @PutMapping("/{id}/plugins")
    public ApiResponse<Void> bindPlugins(HttpServletRequest request, @PathVariable Long id,
                                         @RequestBody Map<String, Object> body) {
        String username = usernameOf(request);
        AgentRepository.Agent existing = agentRepository.findById(id).orElse(null);
        if (existing == null) {
            return ApiResponse.<Void>builder().code(404).message("agent 不存在").build();
        }
        if (!isAdmin(request) && !existing.owner().equals(username)) {
            return ApiResponse.<Void>builder().code(403).message("仅 agent 所有者可绑定插件").build();
        }
        agentRepository.setPlugins(id, toJson(body.get("plugins")));
        return ApiResponse.success(null);
    }

    /** 插件名单读取（v7.0 体验补全）：页面编辑智能体时回显已绑定的插件。 */
    @GetMapping("/{id}/plugins")
    public ApiResponse<List<String>> pluginsOf(@PathVariable Long id) {
        if (agentRepository.findById(id).isEmpty()) {
            return ApiResponse.<List<String>>builder().code(404).message("agent 不存在").build();
        }
        return ApiResponse.success(agentRepository.pluginNames(id));
    }

    private String toJson(Object value) {
        if (value == null) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 校验 agent.model：留空合法；非空必须命中平台已配置模型；配置不可用（单测未注入）时跳过校验。 */
    String validateModel(String rawModel) {
        if (rawModel == null) {
            return null;
        }
        String model = rawModel.trim();
        if (model.isEmpty()) {
            return null;
        }
        List<String> allowed = allowedModels();
        if (allowed.isEmpty() || allowed.contains(model)) {
            return null;
        }
        return "不支持的模型：" + model + "；当前平台可用模型：" + allowed + "（留空使用平台默认模型）";
    }

    List<String> allowedModels() {
        LinkedHashSet<String> set = new LinkedHashSet<>();
        String primary = piAgentProperties != null && piAgentProperties.getModelId() != null
                && !piAgentProperties.getModelId().isBlank()
                ? piAgentProperties.getModelId() : defaultModelId;
        if (primary != null && !primary.isBlank()) {
            set.add(primary.trim());
        }
        if (piAgentProperties != null && piAgentProperties.getFallback() != null
                && piAgentProperties.getFallback().getModels() != null) {
            for (String part : piAgentProperties.getFallback().getModels()) {
                if (part != null && !part.isBlank()) {
                    set.add(part.trim());
                }
            }
        }
        return new ArrayList<>(set);
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
