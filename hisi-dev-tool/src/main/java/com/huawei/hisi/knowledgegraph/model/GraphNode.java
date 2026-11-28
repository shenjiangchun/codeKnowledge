package com.huawei.hisi.knowledgegraph.model;

import lombok.Data;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

/**
 * 图节点模型
 * 用于DAG图展示
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GraphNode {
    /**
     * 节点ID（方法节点ID）
     */
    private String id;

    /**
     * 节点名称（方法名）
     */
    private String name;

    /**
     * 类名
     */
    private String className;

    /**
     * 调用深度
     */
    private Integer depth;

    /**
     * 是否在环中
     */
    private Boolean inCycle;

    /**
     * 调用类型
     */
    private String callType;

    /**
     * 方法签名
     */
    private String signature;

    /**
     * 文件路径
     */
    private String filePath;

    /**
     * 起始行号
     */
    private Integer startLine;

    /**
     * LLM 生成的自然语言描述（可为 null，表示尚未生成）
     */
    private String description;

    /**
     * 节点类型（跨层图区分节点类别）：Method / Component / ApiClient / EntryPoint / FrontendRoute。
     * 纯方法调用链场景下为 null，向后兼容。
     */
    private String nodeType;

    /**
     * 节点所属项目（跨服务调用链里一个图会跨多个项目；单项目图里恒为入口所在项目）
     */
    private String projectPath;

    /**
     * 节点所属微服务（spring.application.name；项目没解析出服务身份时为 null）
     */
    private String serviceName;

    /**
     * 节点语言：java/python 等常规方法；external = 跨服务目标未解析时的占位节点（调用了外部服务，但目标服务没建图或没对上）
     */
    private String language;
}
