package com.huawei.hisi.workflow;

import java.util.Map;

/**
 * 管道节点的输入不再只是「上一节点的输出」——它可以从会话内已有的检查点
 * 重新装配真实输入（{@link DagExecutor} 在计算节点输入时调用）。
 *
 * <p>背景：DagExecutor 是纯管道（每节点输入 = 上一节点输出），而 verify 需要
 * impact/implement/intent/acceptance_criteria 多个上游产物的并集，implement
 * 需要 clarify 的 acceptance_criteria。按管道语义传输入会让这些节点在空输入上
 * 空转（历史缺陷：verify 六项检查恒真）。
 */
public interface CheckpointAwareNode {

    /**
     * 以管道输入（上一节点输出）为底，按会话检查点装配该节点的真实输入。
     *
     * @param sessionId      会话 ID（读取检查点用）
     * @param previousOutput 上一节点的输出（管道语义的输入）
     */
    Map<String, Object> assembleInput(long sessionId, Map<String, Object> previousOutput);
}
