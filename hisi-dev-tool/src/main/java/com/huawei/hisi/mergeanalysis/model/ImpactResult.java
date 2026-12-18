package com.huawei.hisi.mergeanalysis.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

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

    // ─────────── 以下为 F09 / F11 新增，只增不改；旧事件里没有这些字段，读回来是 null / 0 / false ───────────

    /** 合并冲突结论（取自 diff 结果；旧事件里没有时为 null） */
    private DiffResult.MergeConflict mergeConflict;
    /** 将被移除的接口：所属的类被这次合并删掉了，合并后不复存在，不需要为它们做回归 */
    private List<AffectedEntryPoint> removedEntryPoints;
    /** {@code removedEntryPoints.size()} */
    private int removedEntryCount;
    /** 给人看的一句说明：这些接口合并后不复存在，不需要为它们做回归 */
    private String removedEntryNote;
    /** 图谱新鲜度：键名与项目现状的 freshness 一致（summary / graph_commit / graph_branch / graph_generated_at /
     *  code_commit / code_commit_time / stale_classes / stale_examples / source_scan_applicable） */
    private Map<String, Object> freshness;
    /** 图谱构建于某时 / 某提交 → 代码当前提交；有 N 个入口所属的类已不存在，已过滤 */
    private String freshnessSummary;
    /** 受影响入口里，所属的类在当前源码里已经不存在、被过滤掉的个数 */
    private int staleEntryPointsFiltered;
    /** 被过滤掉的过期入口举例（类.方法 + 动词 路径） */
    private List<String> staleEntryPointExamples;
    /** 被过滤掉的类举例（全限定名） */
    private List<String> staleClassExamples;
    /** 报告开头的几行（按顺序）：数据新鲜度、合并冲突结论、将被移除的接口、已过滤的过期入口 */
    private List<String> reportHeader;

    public static final String REMOVED_ENTRY_NOTE =
            "这些接口所属的类被这次合并删除，或者类还在但入口方法被这次合并删除，合并后不复存在，不需要为它们做回归";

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
