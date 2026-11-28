package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.workflow.ClarifyRequiredException;
import com.huawei.hisi.workflow.DagNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 注册为 bean：合入分析的节点链才能被 {@code WorkflowRegistry} 解析，专用入口与通用 /v2/workflow 入口同源。 */
@Slf4j
@Component
public class ImpactAnalysisDagNode implements DagNode {

    private final ImpactAnalysisService impactAnalysisService;
    private final ObjectMapper objectMapper;

    public ImpactAnalysisDagNode(ImpactAnalysisService impactAnalysisService, ObjectMapper objectMapper) {
        this.impactAnalysisService = impactAnalysisService;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "impact_analysis";
    }

    @Override
    public String agentId() {
        return "impact-analysis-v1";
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> input) throws ClarifyRequiredException {
        String projectPath = stringVal(input, "projectPath");
        DiffResult diffResult = extractDiffResult(input);

        if (projectPath == null || diffResult == null) {
            throw new IllegalArgumentException(
                    "ImpactAnalysisDagNode requires projectPath and diffResult in input");
        }

        log.info("[ImpactAnalysisDagNode] projectPath={} files={}", projectPath, diffResult.getTotalFiles());
        // 结论被驳回后重跑：DagExecutor 把反馈注入输入（hitl_feedback），拼进影响面提示词
        String hitlFeedback = stringVal(input, "hitl_feedback");
        ImpactResult impactResult = impactAnalysisService.analyze(projectPath, diffResult, hitlFeedback);

        Map<String, Object> output = new LinkedHashMap<>(input);
        output.put("impactResult", impactResult);
        return output;
    }

    @SuppressWarnings("unchecked")
    private DiffResult extractDiffResult(Map<String, Object> input) {
        Object raw = input.get("diffResult");
        if (raw instanceof DiffResult dr) return dr;
        if (raw instanceof Map<?, ?> map) {
            return objectMapper.convertValue(map, DiffResult.class);
        }
        return null;
    }

    private static String stringVal(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v instanceof String s ? s : null;
    }
}
