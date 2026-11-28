package com.huawei.hisi.knowledgegraph.model;

import lombok.Data;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

/**
 * 图边模型
 * 表示方法之间的调用关系
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GraphEdge {
    /**
     * 源节点ID（调用方）
     */
    private String source;

    /**
     * 目标节点ID（被调用方）
     */
    private String target;

    /**
     * 调用类型: DIRECT/STATIC/INTERFACE/VIRTUAL/LAMBDA/CONSTRUCTOR
     */
    private String callType;

    /**
     * 调用行号
     */
    private Integer callLine;

    /**
     * 是否是环边（构成环的边）
     */
    private Boolean isCycleEdge;

    /**
     * 桥接类型：MAPPER / JPA / MQ / HTTP / FEIGN_PROXY 等；跨服务弱依赖边恒为 REMOTE
     */
    private String bridgeType;

    /**
     * 是否是跨服务弱依赖边（CALLS_REMOTE）。false/null = 项目内调用（CALLS）
     */
    private Boolean remote;

    /**
     * 跨服务边的目标服务（spring.application.name 或调用方写的服务名）；项目内边为 null
     */
    private String targetService;

    /**
     * 跨服务边的置信度：EXACT / INFERRED / AMBIGUOUS / UNRESOLVED；项目内边为 null
     */
    private String confidence;

    /**
     * 跨服务边的匹配证据（如 contract:com.demo.api.UserApi#getUser、http:user-service GET /uc/users/{}）
     */
    private String evidence;
}
