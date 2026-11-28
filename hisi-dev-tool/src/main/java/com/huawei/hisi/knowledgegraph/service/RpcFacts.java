package com.huawei.hisi.knowledgegraph.service;

import lombok.Builder;
import lombok.Data;

import java.util.List;

/** 跨服务匹配用的三类事实：服务身份、RPC 入口契约、出站调用。都是纯数据，落库由 KnowledgeGraphBuilder 统一做。 */
public final class RpcFacts {

    private RpcFacts() {
    }

    /**
     * 一个 RPC 入口的契约：提供方暴露了「哪个接口的哪个方法」。
     * {@code rpcSignature} 是跨服务精确匹配的钥匙：{@code 接口全限定名.方法名(参数类型全限定名,…) [|version|group]}。
     */
    @Data
    @Builder
    public static class RpcContract {
        private String projectPath;
        private String className;
        private String methodName;
        private String methodNodeId;
        /** 接口全限定名（Dubbo interfaceClass / gRPC ImplBase 的外部类 / Feign 接口） */
        private String interfaceName;
        /** 接口全限定名.方法名(参数类型) */
        private String rpcSignature;
        /** dubbo: version / group；grpc: 无；feign: 无 */
        private String version;
        private String group;
        /** DUBBO | GRPC | FEIGN */
        private String protocol;
        /** 所在文件与行号 */
        private String filePath;
        private int line;
    }

    /**
     * 一处出站调用：消费方在哪个方法里调了「哪个接口的哪个方法」。
     * 匹配时拿 {@code targetInterface + targetMethod + paramTypes}（+version/group）去找提供方的 {@link RpcContract}；
     * 没有 {@code targetInterface} 的（RestTemplate/WebClient/MQ）走服务名+路径模板 / topic。
     */
    @Data
    @Builder
    public static class OutboundCall {
        private String projectPath;
        private String callerMethodNodeId;
        private String callerClassName;
        private String callerMethodName;
        /** FEIGN | DUBBO | GRPC | HTTP | MQ */
        private String protocol;
        /** 目标接口全限定名（Feign 接口 / Dubbo 接口 / gRPC service 外部类）；HTTP/MQ 为空 */
        private String targetInterface;
        private String targetMethod;
        /** 参数类型全限定名列表，逗号分隔 */
        private String paramTypes;
        private String version;
        private String group;
        /** 目标服务名：Feign name/value；HTTP 的 URL 主机名；MQ 为空 */
        private String targetServiceName;
        /** HTTP 动词（FEIGN/HTTP） */
        private String httpMethod;
        /** HTTP 路径模板（变量段已归一成 {}） */
        private String path;
        /** MQ：topic 或 exchange|routingKey */
        private String topic;
        private String callLine;
        /** 证据：调用点源码片段，供人核对 */
        private String evidence;
        /** 稳定 id：projectPath + callerMethodNodeId + 序号哈希 */
        private String outboundId;
    }

    /** 一个文件一次扫描的产出。 */
    @Data
    @Builder
    public static class FileFacts {
        private List<RpcContract> contracts;
        private List<OutboundCall> outboundCalls;
    }

    /** 把接口全限定名、方法名、参数类型拼成匹配键。 */
    public static String signatureOf(String interfaceName, String methodName, List<String> paramTypes) {
        StringBuilder sb = new StringBuilder(interfaceName).append('.').append(methodName).append('(');
        for (int i = 0; i < paramTypes.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(paramTypes.get(i));
        }
        return sb.append(')').toString();
    }
}
