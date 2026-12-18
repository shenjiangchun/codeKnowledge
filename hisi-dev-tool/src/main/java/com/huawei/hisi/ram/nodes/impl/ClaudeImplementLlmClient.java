package com.huawei.hisi.ram.nodes.impl;

import com.huawei.hisi.ram.nodes.RejectionFeedback;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实现方案阶段的提示词与结果归一化（基类）。执行方式由子类决定：当前是 pi 会话（{@link PiImplementLlmClient}）。
 */
@Slf4j
public abstract class ClaudeImplementLlmClient {
    protected final StubImplementLlmClient fallback;

    public ClaudeImplementLlmClient(StubImplementLlmClient fallback) {
        this.fallback = fallback;
    }


    protected static final String SYSTEM_PROMPT = """
            你是一名资深技术架构师，负责根据影响分析结果和验收标准，编写"需求实现方案"。

            你必须返回一个 JSON 对象（不要 prose、不要 markdown fences），结构如下：

            {
              "biz_plan": {
                "steps": ["<有序实现步骤>", ...],
                "data_flow": "<一段话描述数据流向>",
                "acceptance_mapping": {
                  "AC1": ["Step1", "Step2"],
                  "AC2": ["Step3"]
                }
              },
              "api_changes": [
                {
                  "endpoint": "POST /api/req/deliver",
                  "current_behavior": "当前行为描述",
                  "new_behavior": "修改后行为描述",
                  "method_ref": "ReqController#deliver"
                }
              ],
              "state_machine_changes": [
                {
                  "enum_type": "ReqStatus",
                  "old_values": ["初始","设计","已发行"],
                  "new_values": ["初始","设计","开发","测试"],
                  "migration_note": "存量'已发行'→'设计'，历史快照不处理"
                }
              ],
              "data_model_changes": [
                {
                  "entity": "Requirement",
                  "field": "status",
                  "change_type": "ENUM_UPDATE",
                  "detail": "枚举值替换"
                }
              ],
              "config_changes": [
                {
                  "key": "req.status.flow.initial-transition",
                  "old_value": "初始→已发行",
                  "new_value": "初始→设计"
                }
              ]
            }

            规则：
            - biz_plan.steps: 3-7个具体的、有序的实现步骤，覆盖所有AC
            - biz_plan.data_flow: 一段话描述数据流向和关键角色
            - biz_plan.acceptance_mapping: 每个AC映射到覆盖它的步骤编号
            - api_changes: 每个受影响的API端点，必须包含current和new behavior对比
            - state_machine_changes: 枚举/状态值变更；无则为空数组
            - data_model_changes: 实体/字段变更；无则为空数组
            - config_changes: 配置项变更；无则为空数组
            - 所有自然语言值使用简体中文
            - JSON key、文件路径、类名/方法名、HTTP路由保持原样
            """;

    protected String buildUserPrompt(Map<String, Object> impactOutput, List<String> acs) {
        StringBuilder sb = new StringBuilder();
        // 人工门的驳回意见单独成段交给模型，不混在影响分析的转储里
        Map<String, Object> shown = new LinkedHashMap<>(impactOutput == null ? Map.of() : impactOutput);
        String feedback = shown.remove(RejectionFeedback.KEY) instanceof String s && !s.isBlank() ? s : null;
        sb.append("Impact analysis output:\n");
        sb.append(shown).append("\n\n");
        sb.append("Acceptance criteria:\n");
        if (acs == null || acs.isEmpty()) {
            sb.append("(none provided)\n");
        } else {
            for (String c : acs) sb.append("- ").append(c).append("\n");
        }
        sb.append("\n");
        if (feedback != null) {
            sb.append(RejectionFeedback.promptBlock(feedback));
            sb.append("这是上一版实现方案被驳回后的重做：步骤、接口变化、验收映射都要按意见改，不要原样重发上一版。\n\n");
        }
        sb.append("Return the JSON object now.");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> normalize(Map<String, Object> raw,
                                          Map<String, Object> impactOutput,
                                          List<String> acs,
                                          String model) {
        if (raw == null) {
            return fallback.draft(impactOutput, acs, model);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> biz = asMap(raw.get("biz_plan"));
        Map<String, Object> normBiz = new LinkedHashMap<>();
        normBiz.put("steps", asList(biz.get("steps")));
        normBiz.put("data_flow", biz.get("data_flow") instanceof String s ? s : "");
        normBiz.put("acceptance_mapping",
                biz.get("acceptance_mapping") instanceof Map m ? m : new LinkedHashMap<>());
        out.put("biz_plan", normBiz);
        out.put("api_changes", asList(raw.get("api_changes")));
        out.put("state_machine_changes", asList(raw.get("state_machine_changes")));
        out.put("data_model_changes", asList(raw.get("data_model_changes")));
        out.put("config_changes", asList(raw.get("config_changes")));
        // 对驳回意见（或校验阻塞项）的逐条回应：原样带给下游与导出
        List<String> responses = RejectionFeedback.responsesOf(raw);
        if (!responses.isEmpty()) {
            out.put(RejectionFeedback.RESPONSES_KEY, responses);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }

    private List<Object> asList(Object o) {
        return o instanceof List<?> l ? List.copyOf(l) : List.of();
    }
}
