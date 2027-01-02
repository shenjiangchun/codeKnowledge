package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.knowledgegraph.model.BridgeRelation;
import com.huawei.hisi.knowledgegraph.model.BridgeStats;
import com.huawei.hisi.knowledgegraph.model.CallChainGraphResponse;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import org.springframework.http.ResponseEntity;
import com.huawei.hisi.neo4j.model.SqlNode;
import java.util.List;
import java.util.Map;

/**
 * 知识图谱只读查询的领域契约。
 *
 * <p>抽取动机：此前 MCP 工具、架构诊断、工作台证据阶段、架构 ReAct 工具、V2 控制器共 10 处
 * 直接依赖 {@code KnowledgeGraphController}（HTTP 层）的 Java 方法——依赖方向反了。
 * 现在它们依赖本接口；控制器实现本接口，HTTP 端点照旧。零逻辑搬运、零协议变化。</p>
 */
public interface KnowledgeGraphQueries {

    ApiResponse<List<GenerationTask>> getArchitectureAnalysisStatus( String projectPath, List<String> projectPaths);

    ApiResponse<List<Map<String, Object>>> getBatchStatus( List<String> projectPaths);

    ApiResponse<Map<String, Object>> getBlastRadius( String nodeId, int maxDepth, String projectPath, List<String> projectPaths, boolean crossService);
    ApiResponse<Map<String, Object>> getBlastRadius( String nodeId, int maxDepth, String projectPath, List<String> projectPaths);

    ApiResponse<BridgeStats> getBridgeStats( String projectPath, List<String> projectPaths);

    ApiResponse<List<Map<String, Object>>> getBridgesByType( String bridgeType, String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getCallChainByKey( String entryKey, String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getCallChainByKey( String entryKey, String projectPath, List<String> projectPaths, boolean crossService);

    /** 触发独立的架构领域分析(V2 控制器转发);写操作,但 V2 直调,归入契约保持依赖方向一致。 */
    ApiResponse<Map<String, Object>> runArchitectureAnalysis( String projectPath, List<String> projectPaths);

    ApiResponse<CallChainGraphResponse> getCallChainGraph( String entryKey, String projectPath, List<String> projectPaths, boolean includeCycles, int maxDepth, boolean crossService);

    ApiResponse<List<Map<String, Object>>> getCallChainsAffecting( String className, String methodName, String projectPath, List<String> projectPaths, boolean crossService);
    ApiResponse<List<Map<String, Object>>> getCallChainsAffecting( String className, String methodName, String projectPath, List<String> projectPaths);
    /** 多仓消歧：nodeId 精确指定方法（className/methodName 可空）；或 projectPath 收窄仓库，否则同名跨仓返回 400。 */
    ApiResponse<List<Map<String, Object>>> getCallChainsAffecting( String className, String methodName, String projectPath, List<String> projectPaths, boolean crossService, String nodeId);

    ApiResponse<CallChainGraphResponse> getCalleesTree( String className, String methodName, String projectPath, List<String> projectPaths, int maxDepth, boolean crossService);
    ApiResponse<CallChainGraphResponse> getCalleesTree( String className, String methodName, String projectPath, List<String> projectPaths, int maxDepth);
    /** 多仓消歧：nodeId 精确指定方法（className/methodName 可空）；或 projectPath 收窄仓库，否则同名跨仓返回 400。 */
    ApiResponse<CallChainGraphResponse> getCalleesTree( String className, String methodName, String projectPath, List<String> projectPaths, int maxDepth, boolean crossService, String nodeId);

    ApiResponse<Map<String, Object>> getClassEgoNet( String projectPath, List<String> projectPaths, List<String> packages);

    ApiResponse<Map<String, Object>> getClassLayerViolations( String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getClasses( String projectPath, List<String> projectPaths, int page, int pageSize, String keyword);

    ApiResponse<Map<String, Object>> getDashboard( String projectPath, List<String> projectPaths, String language);

    ApiResponse<List<String>> getDistinctEntryTypes( String projectPath, List<String> projectPaths);

    ApiResponse<CallChainGraphResponse> getDownstreamCallChain( String nodeId, String projectPath, List<String> projectPaths, int maxDepth, boolean crossService);
    ApiResponse<CallChainGraphResponse> getDownstreamCallChain( String nodeId, String projectPath, List<String> projectPaths, int maxDepth);

    ApiResponse<Map<String, Object>> getDsm( String projectPath, List<String> projectPaths, String language, String level);

    ApiResponse<Map<String, Object>> getDsmDrillDown( String projectPath, List<String> projectPaths, List<String> modules);

    ApiResponse<Map<String, Object>> getEntryPoints( String projectPath, List<String> projectPaths, String entryType, int page, int pageSize);
    default ApiResponse<Map<String, Object>> getEntryPoints( String projectPath, List<String> projectPaths, String entryType, int page, int pageSize, String keyword) {
        return getEntryPoints(projectPath, projectPaths, entryType, page, pageSize);
    }

    ResponseEntity<Map<String, Object>> getGitStatus( String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getLayerDomainMatrix( String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getMethodDetail( String nodeId, String projectPath, List<String> projectPaths);

    ApiResponse<List<Map<String, Object>>> getMethodsByClass( String className, String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getPackageCycles( String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getPackageDependencies( String projectPath, List<String> projectPaths);

    ApiResponse<List<String>> getProjects();

    ApiResponse<Map<String, Object>> getRootEntries( String className, String methodName, String projectPath, List<String> projectPaths, boolean crossService);
    ApiResponse<Map<String, Object>> getRootEntries( String className, String methodName, String projectPath, List<String> projectPaths);
    /** 多仓消歧：nodeId 精确指定方法（className/methodName 可空）；或 projectPath 收窄仓库，否则同名跨仓返回 400。 */
    ApiResponse<Map<String, Object>> getRootEntries( String className, String methodName, String projectPath, List<String> projectPaths, String nodeId, boolean crossService);

    ApiResponse<Map<String, Object>> getServiceTopology( String projectPath, List<String> projectPaths, String language);

    ApiResponse<Map<String, Object>> getStatus( String projectPath, List<String> projectPaths);

    ApiResponse<CallChainGraphResponse> getUpstreamCallChain( String nodeId, String projectPath, List<String> projectPaths, int maxDepth, boolean crossService);

    ApiResponse<List<Map<String, Object>>> searchMethods( String keyword, String projectPath, List<String> projectPaths, int limit);

    ApiResponse<List<BridgeRelation>> getMethodBridges( String nodeId, String projectPath, List<String> projectPaths);

    ApiResponse<List<SqlNode>> getMyBatisSqlList( String projectPath, List<String> projectPaths, String mapperInterface, String statementType);

    ApiResponse<CallChainGraphResponse> getFeignCallChain( String serviceName, String projectPath, List<String> projectPaths, int maxDepth);

    ApiResponse<CallChainGraphResponse> getMQCallChain( String topic, String projectPath, List<String> projectPaths, int maxDepth);

    ApiResponse<List<String>> getInterfaces( String className, String projectPath, List<String> projectPaths);

    ApiResponse<List<String>> getImplementations( String interfaceName, String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getDomains( String projectPath, List<String> projectPaths, String language);

    ApiResponse<Map<String, Object>> getHotspots( String projectPath, List<String> projectPaths, String language, int limit);

    ApiResponse<Map<String, Object>> getModuleCycles( String projectPath, List<String> projectPaths);

    ApiResponse<Map<String, Object>> getClassDependencies( String projectPath, List<String> projectPaths, List<String> packages);

    ApiResponse<Map<String, Object>> getBuildModuleLayerViolations( String projectPath, List<String> projectPaths);
}
