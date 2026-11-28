package com.huawei.hisi.ram.kg.dto;

/**
 * 一条跨服务弱依赖关系（CALLS_REMOTE）：某个方法调出去的，或调进来的。
 *
 * @param direction       OUT = 该方法调外部服务；IN = 外部服务调该方法
 * @param nodeId          另一端方法的 nodeId（未解析时是 external: 占位节点）
 * @param protocol        FEIGN / DUBBO / GRPC / HTTP / MQ
 * @param confidence      EXACT / INFERRED / AMBIGUOUS / UNRESOLVED
 * @param targetService   边上记的目标服务名（调用方写的服务名，或提供方的 spring.application.name）
 * @param targetEndpoint  目标端点：契约签名、HTTP「动词 路径」或 topic
 * @param evidence        匹配证据
 */
public record RemoteDep(String direction, String nodeId, String className, String methodName,
                        String projectPath, String serviceName, String protocol, String confidence,
                        String targetService, String targetEndpoint, Integer callLine, String evidence, boolean external) {
}
