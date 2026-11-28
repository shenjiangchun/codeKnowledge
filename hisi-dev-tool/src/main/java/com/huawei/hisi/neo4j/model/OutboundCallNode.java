package com.huawei.hisi.neo4j.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.neo4j.core.schema.Id;
import org.springframework.data.neo4j.core.schema.Node;
import org.springframework.data.neo4j.core.schema.Property;

/**
 * 出站调用节点：消费方「在哪个方法里调了哪个接口的哪个方法」。
 *
 * <p>单独成节点而不是 {@code CALLS} 边：跨服务目标在别的项目里，匹配前不知道连到谁；
 * 而且弱依赖不该被 {@code [:CALLS*]} 遍历当强调用穿过。匹配后的结果另落 {@code CALLS_REMOTE} 边。
 * 与调用方方法的关系 {@code (:Method)-[:HAS_OUTBOUND]->(:OutboundCall)}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Node("OutboundCall")
public class OutboundCallNode {

    @Id
    @Property("outboundId")
    private String outboundId;

    @Property("projectPath")
    private String projectPath;

    @Property("callerMethodNodeId")
    private String callerMethodNodeId;

    @Property("callerClassName")
    private String callerClassName;

    @Property("callerMethodName")
    private String callerMethodName;

    /** FEIGN | DUBBO | GRPC | HTTP | MQ */
    @Property("protocol")
    private String protocol;

    /** 目标接口全限定名（Feign/Dubbo 接口、gRPC 外部类）；HTTP/MQ 为空 */
    @Property("targetInterface")
    private String targetInterface;

    @Property("targetMethod")
    private String targetMethod;

    /** 形参类型全限定名，逗号分隔 */
    @Property("paramTypes")
    private String paramTypes;

    @Property("version")
    private String version;

    @Property("group")
    private String group;

    /** 目标服务名：Feign name/value；HTTP 的 URL 主机名 */
    @Property("targetServiceName")
    private String targetServiceName;

    @Property("httpMethod")
    private String httpMethod;

    /** 路径模板（变量段已归一成 {}） */
    @Property("path")
    private String path;

    /** MQ：topic 或 exchange|routingKey */
    @Property("topic")
    private String topic;

    @Property("callLine")
    private String callLine;

    /** 调用点源码片段 */
    @Property("evidence")
    private String evidence;
}
