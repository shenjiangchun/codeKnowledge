package com.huawei.hisi.mergeanalysis.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 需要能被 Jackson 反序列化（节点重跑时从事件表读回），原因见 {@link DiffResult}。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ImpactResult {
    private List<AffectedEntryPoint> affectedEntryPoints;
    private List<CallChainEdge> callChainEdges;
    /** 受影响的 HTTP 入口被哪些前端调用点调用（CALLS_BACKEND 反向，带置信度） */
    private List<FrontendCaller> affectedFrontendCallers;
    private String businessImpactSummary;
    private String riskLevel;
    /** 受影响入口里属于别的微服务的个数（隔着机机接口调进来的） */
    private int crossServiceEntryCount;
    /** 受影响入口所属的微服务（去重），当前项目排在最前 */
    private List<String> affectedServices;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AffectedEntryPoint {
        private String nodeId;
        private String entryType;
        private String httpMethod;
        private String urlPattern;
        private String className;
        private String methodName;
        /** 入口所属项目（跨服务时与当前项目不同） */
        private String projectPath;
        /** 入口所属微服务（spring.application.name；解析不出时为项目目录名） */
        private String serviceName;
        /** 原始入口标识：HTTP 为「动词 路径」，Feign 为「服务|动词 路径」，MQ 为「MQ:类.方法:topic」 */
        private String entryKey;
        /** 是否别的微服务的入口（跨服务影响点） */
        private Boolean crossService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CallChainEdge {
        private String callerId;
        private String callerName;
        private String calleeId;
        private String calleeName;
        private String callType;
    }

    /** 受影响的前端调用点（跨层边 CALLS_BACKEND 带出）。 */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FrontendCaller {
        /** 被调的后端入口（EntryPoint.entryId） */
        private String entryId;
        /** 前端调用点 URL */
        private String url;
        /** 前端源文件 */
        private String sourceFile;
        /** 前端组件/页面 */
        private String componentName;
        /** 前端项目路径 */
        private String projectPath;
        /** 跨层边置信度：EXACT / INFERRED / AMBIGUOUS */
        private String confidence;
    }
}
