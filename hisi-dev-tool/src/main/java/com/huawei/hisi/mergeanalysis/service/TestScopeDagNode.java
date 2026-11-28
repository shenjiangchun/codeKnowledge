package com.huawei.hisi.mergeanalysis.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.mergeanalysis.model.DiffResult;
import com.huawei.hisi.mergeanalysis.model.ImpactResult;
import com.huawei.hisi.mergeanalysis.model.TestScopeResult;
import com.huawei.hisi.workflow.ClarifyRequiredException;
import com.huawei.hisi.workflow.DagNode;
import com.huawei.hisi.workflow.NodeEventSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** 注册为 bean：合入分析的节点链才能被 {@code WorkflowRegistry} 解析，专用入口与通用 /v2/workflow 入口同源。 */
@Slf4j
@Component
public class TestScopeDagNode implements DagNode {

    private final TestScopeService testScopeService;
    private final ObjectMapper objectMapper;

    public TestScopeDagNode(TestScopeService testScopeService, ObjectMapper objectMapper) {
        this.testScopeService = testScopeService;
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "test_scope";
    }

    @Override
    public String agentId() {
        return "test-scope-v1";
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> input) throws ClarifyRequiredException {
        return run(input, null);
    }

    /** 带过程消息：测试范围是分批生成的，每一批的开始 / 完成各推一条，前端显示「第 N/M 批」。 */
    @Override
    public Map<String, Object> execute(Map<String, Object> input, NodeEventSink sink) throws ClarifyRequiredException {
        return run(input, sink);
    }

    private Map<String, Object> run(Map<String, Object> input, NodeEventSink sink) throws ClarifyRequiredException {
        ImpactResult impactResult = extractImpactResult(input);
        DiffResult diffResult = extractDiffResult(input);

        if (impactResult == null || diffResult == null) {
            throw new IllegalArgumentException(
                    "TestScopeDagNode requires impactResult and diffResult in input");
        }

        log.info("[TestScopeDagNode] entryPoints={}", impactResult.getAffectedEntryPoints() != null
                ? impactResult.getAffectedEntryPoints().size() : 0);
        TestScopeResult testScopeResult = testScopeService.generateTestScope(impactResult, diffResult,
                sink == null ? null : sink::emit);

        Map<String, Object> output = new LinkedHashMap<>(input);
        output.put("testScopeResult", testScopeResult);
        return output;
    }

    @SuppressWarnings("unchecked")
    private ImpactResult extractImpactResult(Map<String, Object> input) {
        Object raw = input.get("impactResult");
        if (raw instanceof ImpactResult ir) return ir;
        if (raw instanceof Map<?, ?> map) {
            return objectMapper.convertValue(map, ImpactResult.class);
        }
        return null;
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
}
