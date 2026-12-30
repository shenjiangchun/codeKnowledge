package com.huawei.hisi.neo4j.repository;

import com.huawei.hisi.neo4j.model.MethodNode;
import com.huawei.hisi.neo4j.model.VectorSearchResult;
import org.springframework.data.neo4j.repository.Neo4jRepository;
import org.springframework.data.neo4j.repository.query.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 方法节点 Repository (Neo4j)
 * 提供基础 CRUD 和自定义查询方法
 */
@Repository
public interface Neo4jMethodNodeRepository extends Neo4jRepository<MethodNode, String> {

    /**
     * 根据节点ID查询（2026-12-30 性能采样治理：不加载 descriptionEmbedding / codeEmbedding）。
     *
     * <p>调用链图构建对路径上每个节点都会调一次本方法；此前派生查询 {@code RETURN m} 会把两个
     * 嵌入向量一起取回，4096 维向量在 {@code FloatArrayReadingConverter} 里先装箱成
     * {@code List<Double>} 再转 {@code float[]}（实测调用链图接口每请求分配 ~11 MB）。
     * 需要向量的地方走 {@link #findByProjectPathWithoutRelationshipsPage} 等专用查询。</p>
     */
    @Query("""
        MATCH (m:Method {nodeId: $nodeId})
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    Optional<MethodNode> findByNodeId(@Param("nodeId") String nodeId);

    /**
     * 批量根据节点ID查询
     * 用于调用链图构建时一次性获取所有方法节点
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.nodeId IN $nodeIds
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description
        """)
    List<MethodNode> findAllByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 根据项目路径查询所有方法节点
     */
    List<MethodNode> findByProjectPath(String projectPath);

    /**
     * 根据项目路径查询所有方法节点（不加载关系，仅用于批量处理）
     * 使用投影避免加载 CALLS 关系，大幅提升查询性能
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               m.descriptionEmbedding as descriptionEmbedding, m.codeEmbedding as codeEmbedding
        """)
    List<MethodNode> findByProjectPathWithoutRelationships(@Param("projectPath") String projectPath);

    /**
     * 分页查询项目下方法节点（2026-12-30 内存治理：向量生成阶段不再整仓一次装进内存）。
     * 按 nodeId 排序保证分页稳定；字段与 {@link #findByProjectPathWithoutRelationships} 同口径。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               m.descriptionEmbedding as descriptionEmbedding, m.codeEmbedding as codeEmbedding
        ORDER BY m.nodeId
        SKIP $skip LIMIT $limit
        """)
    List<MethodNode> findByProjectPathWithoutRelationshipsPage(@Param("projectPath") String projectPath,
                                                               @Param("skip") int skip,
                                                               @Param("limit") int limit);

    /**
     * 统计项目下待处理方法数（缺描述 或 缺任一向量；断点续传口径与向量生成一致）。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.description IS NULL OR m.description = ''
           OR m.descriptionEmbedding IS NULL OR m.codeEmbedding IS NULL
        RETURN count(m)
        """)
    long countPendingVectors(@Param("projectPath") String projectPath);

    /**
     * 根据服务名查询所有方法节点（2026-12-30 PERF-2：字段投影排除 descriptionEmbedding/codeEmbedding，
     * 原派生查询 RETURN m 会把 4096 维向量一并拉回 Java，命中数千方法时放大到数百 MB 堆）。
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.serviceName = $serviceName
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByServiceName(@Param("serviceName") String serviceName);

    /** 2026-12-30 PERF-2：按项目范围 + 服务名（过滤下推到 Cypher；投影不含向量）。 */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths AND m.serviceName = $serviceName
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndServiceName(
        @Param("projectPaths") List<String> projectPaths,
        @Param("serviceName") String serviceName
    );

    /**
     * 根据类名查询方法节点
     */
    List<MethodNode> findByClassName(String className);

    /**
     * 根据方法名查询方法节点
     */
    List<MethodNode> findByMethodName(String methodName);

    /**
     * 根据项目路径和类名查询
     */
    List<MethodNode> findByProjectPathAndClassName(String projectPath, String className);

    /**
     * 删除项目下的所有方法节点
     * 使用 DETACH DELETE 同时删除关联的 CALLS 关系
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        DETACH DELETE m
        """)
    void deleteByProjectPath(String projectPath);

    /**
     * 分批删除项目下的方法节点，避免单事务内存溢出
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WITH m LIMIT $batchSize
        DETACH DELETE m
        RETURN count(*) AS deleted
        """)
    long deleteByProjectPathBatch(@Param("projectPath") String projectPath, @Param("batchSize") int batchSize);

    /**
     * 统计项目下的方法节点数量
     */
    long countByProjectPath(String projectPath);

    /**
     * [批量聚合] 按多项目路径列表统计方法节点数量（Cypher IN）。
     * 用于多项目场景下一次性聚合多个项目的方法节点总数。
     * 调用方需先用 PathUtils.normalize 把所有路径规范化为正斜杠格式。
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
        RETURN count(m)
        """)
    long countByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * [诊断] 统计项目下拥有 descriptionEmbedding 的方法节点数量
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NOT NULL
        RETURN count(m)
        """)
    long countByProjectPathWithDescriptionEmbedding(@Param("projectPath") String projectPath);

    /**
     * [诊断] 不设阈值，返回 descriptionEmbedding 向量索引检索的 topK 真实分数
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_description_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath = $projectPath
        RETURN {className: m.className, methodName: m.methodName, description: m.description, score: score} AS info
        ORDER BY score DESC
        """)
    List<Map<String, Object>> diagnosticTopScoresByDescription(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("topK") int topK
    );

    /**
     * [诊断] 检查数据库中实际存储的向量维度
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NOT NULL
        RETURN {className: m.className, methodName: m.methodName, dimension: size(m.descriptionEmbedding)} AS info
        LIMIT 10
        """)
    List<Map<String, Object>> diagnosticCheckVectorDimensions(
        @Param("projectPath") String projectPath
    );

    /**
     * [诊断] 检查向量索引的配置信息。
     * SQL 那个索引名用 sql_node_vector_index——SQL 向量检索（Neo4jSqlNodeRepository）实际查询的就是它；
     * sql_vector_index 是已废弃的旧名（Neo4jInitializer 启动时会 DROP），查它永远得到空。
     */
    @Query("""
        SHOW INDEXES YIELD name, type, state, options
        WHERE name IN ['method_description_vector_index', 'method_code_vector_index', 'sql_node_vector_index']
        RETURN {name: name, type: type, state: state, options: options} AS info
        """)
    List<Map<String, Object>> diagnosticCheckVectorIndexes();

    /**
     * [诊断] 不使用向量索引，直接扫描节点计算相似度（用于对比）
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NOT NULL
        WITH m, vector.similarity.cosine(m.descriptionEmbedding, $embedding) AS score
        WHERE score >= $threshold
        RETURN {className: m.className, methodName: m.methodName, description: m.description, score: score} AS info
        ORDER BY score DESC
        LIMIT $topK
        """)
    List<Map<String, Object>> diagnosticDirectSimilaritySearch(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 查询调用者 - 谁调用了这个方法
     * 返回所有调用指定方法的节点
     */
    @Query("""
        MATCH (caller:Method)-[:CALLS]->(callee:Method {nodeId: $nodeId})
        RETURN caller
        """)
    List<MethodNode> findCallers(@Param("nodeId") String nodeId);

    /**
     * 增量刷新 Phase D 范围解析（2026-12-30 R4）：未变更文件里，哪些文件调用了变更文件中的方法。
     * 这些文件的调用边会在 Phase B 删除变更节点时一并消失，必须重新解析重建；
     * 必须在删除之前查询（删除后这些 CALLS 边就没了）。
     *
     * @return 去重后的调用方文件路径（规范化形式，与 Method.filePath 同口径）
     */
    @Query("""
        MATCH (caller:Method {projectPath: $projectPath})-[:CALLS]->(callee:Method {projectPath: $projectPath})
        WHERE callee.filePath IN $changedFilePaths
          AND caller.filePath IS NOT NULL
          AND NOT caller.filePath IN $changedFilePaths
        RETURN DISTINCT caller.filePath AS filePath
        """)
    List<String> findCallerFilePathsByCalleeFilePaths(@Param("projectPath") String projectPath,
                                                      @Param("changedFilePaths") List<String> changedFilePaths);

    /**
     * 查询被调用者 - 这个方法调用了哪些方法
     * 返回指定方法调用的所有节点
     */
    @Query("""
        MATCH (caller:Method {nodeId: $nodeId})-[:CALLS]->(callee:Method)
        RETURN callee
        """)
    List<MethodNode> findCallees(@Param("nodeId") String nodeId);

    /**
     * 查询调用链 - 向上追溯N层
     * 注意：Neo4j 不允许在变长关系长度中使用参数（包括 SpEL 转出的参数），
     *       因此固定上限为 10，再用 WHERE length(path) <= $depth 过滤实际深度。
     */
    @Query("""
        MATCH path = (caller:Method)-[:CALLS*1..10]->(callee:Method {nodeId: $nodeId})
        WHERE length(path) <= $depth
        RETURN DISTINCT caller
        """)
    List<MethodNode> findCallersUpToDepth(@Param("nodeId") String nodeId, @Param("depth") int depth);

    /**
     * 查找指定类的所有方法的上游调用者（用于 className + "*" 通配符场景）。
     * 匹配目标类及其内部类（$ 分隔符），向上追溯 N 层 CALLS 链。
     */
    @Query("""
        MATCH (target:Method)
        WHERE (target.className = $className OR target.className STARTS WITH $className + '$')
          AND target.projectPath = $projectPath
        MATCH path = (caller:Method)-[:CALLS*1..10]->(target)
        WHERE length(path) <= $maxDepth
        RETURN DISTINCT caller
        """)
    List<MethodNode> findCallersUpToDepthByClassName(
        @Param("projectPath") String projectPath,
        @Param("className") String className,
        @Param("maxDepth") int maxDepth
    );

    /**
     * 跨服务版：路径走 CALLS 与 CALLS_REMOTE 的并集——别的微服务隔着 Feign / Dubbo / HTTP / MQ
     * 依赖到这个类的调用方也算上游，不限定在 projectPath 里。
     */
    @Query("""
        MATCH (target:Method)
        WHERE (target.className = $className OR target.className STARTS WITH $className + '$')
          AND target.projectPath = $projectPath
        MATCH path = (caller:Method)-[:CALLS|CALLS_REMOTE*1..10]->(target)
        WHERE length(path) <= $maxDepth
        RETURN DISTINCT caller
        """)
    List<MethodNode> findCallersUpToDepthByClassNameCrossService(
        @Param("projectPath") String projectPath,
        @Param("className") String className,
        @Param("maxDepth") int maxDepth
    );

    /** 某方法的上游调用者（跨服务）：CALLS 与 CALLS_REMOTE 的并集。 */
    @Query("""
        MATCH path = (caller:Method)-[:CALLS|CALLS_REMOTE*1..10]->(callee:Method {nodeId: $nodeId})
        WHERE length(path) <= $depth
        RETURN DISTINCT caller
        """)
    List<MethodNode> findCallersUpToDepthCrossService(@Param("nodeId") String nodeId, @Param("depth") int depth);

    /**
     * 查询调用链 - 向下追溯N层
     * 注意：Neo4j 不允许在变长关系长度中使用参数（包括 SpEL 转出的参数），
     *       因此固定上限为 10，再用 WHERE length(path) <= $depth 过滤实际深度。
     */
    @Query("""
        MATCH path = (caller:Method {nodeId: $nodeId})-[:CALLS*1..10]->(callee:Method)
        WHERE length(path) <= $depth
        RETURN DISTINCT callee
        """)
    List<MethodNode> findCalleesUpToDepth(@Param("nodeId") String nodeId, @Param("depth") int depth);

    /**
     * 跨项目下游调用链 — 遍历 CALLS 关系（包含同项目内部调用和跨服务 EXTERNAL_CALL）
     * 用于多项目模式下追踪跨服务调用
     */
    @Query("""
        MATCH path = (start:Method {nodeId: $nodeId})-[:CALLS*1..10]->(end:Method)
        WHERE length(path) <= $depth
        RETURN DISTINCT end
        """)
    List<MethodNode> findDownstreamCrossService(@Param("nodeId") String nodeId, @Param("depth") int depth);

    /**
     * 跨项目上游调用链 — 遍历 CALLS 关系（包含同项目内部调用和跨服务 EXTERNAL_CALL）
     * 用于多项目模式下追踪跨服务调用
     */
    @Query("""
        MATCH path = (start:Method)-[:CALLS*1..10]->(end:Method {nodeId: $nodeId})
        WHERE length(path) <= $depth
        RETURN DISTINCT start
        """)
    List<MethodNode> findUpstreamCrossService(@Param("nodeId") String nodeId, @Param("depth") int depth);

    /**
     * 查询入口点的完整调用链
     * EntryPoint通过methodNodeId属性关联Method节点
     */
    @Query("""
        MATCH (entry:EntryPoint {entryId: $entryId})
        WITH entry.methodNodeId as entryMethodId
        MATCH (entryMethod:Method {nodeId: entryMethodId})
        MATCH path = (entryMethod)-[:CALLS*0..]->(method:Method)
        RETURN DISTINCT method
        """)
    List<MethodNode> findMethodsByEntryPoint(@Param("entryId") String entryId);

    /**
     * 根据方法名模糊查询（2026-12-30 PERF-2：投影排除向量；跨项目范围请优先用
     * {@link #findByProjectPathsAndMethodNameContaining} 把项目过滤下推到 Cypher）。
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.methodName CONTAINS $keyword
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByMethodNameContaining(@Param("keyword") String keyword);

    /**
     * 批量创建调用关系
     * 使用 UNWIND 批量创建 CALLS 关系
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MATCH (callee:Method {nodeId: rel.calleeId})
        MERGE (caller)-[r:CALLS]->(callee)
        SET r.callType = rel.callType,
            r.callLine = rel.callLine,
            r.bridgeType = rel.bridgeType,
            r.sqlId = rel.sqlId,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint
        """)
    void createCallRelations(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 批量创建 bridge 调用关系（HTTP/MQ 跨服务）
     * callee 使用 MERGE 而非 MATCH，自动创建占位 bridge 节点
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (caller:Method {nodeId: rel.callerId})
        MERGE (callee:Method {nodeId: rel.calleeId})
        ON CREATE SET callee.methodName = rel.targetEndpoint,
                      callee.className  = rel.bridgeType,
                      callee.language   = 'external',
                      callee.projectPath = rel.targetService
        MERGE (caller)-[r:CALLS]->(callee)
        SET r.callType = rel.callType,
            r.callLine = rel.callLine,
            r.bridgeType = rel.bridgeType,
            r.targetService = rel.targetService,
            r.targetEndpoint = rel.targetEndpoint
        """)
    void createBridgeRelations(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 批量创建 CONTAINS 关系（codegraph contains 边）
     * 方向: (parent:Method) -[:CONTAINS]-> (child:Method)
     * 用于表达文件/类/方法层级（一期 parent/child 均为 Method 节点）。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (parent:Method {nodeId: rel.parentId})
        MATCH (child:Method {nodeId: rel.childId})
        MERGE (parent)-[r:CONTAINS]->(child)
        SET r.projectPath = rel.projectPath
        """)
    void createContainsRelations(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 批量创建 IMPORTS 关系（codegraph imports 边）
     * 方向: (source:Method) -[:IMPORTS]-> (target:Method)
     * 一期两端均映射为 Method 节点（文件级 import 暂以源/目标文件首个符号节点代表）。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (source:Method {nodeId: rel.sourceId})
        MATCH (target:Method {nodeId: rel.targetId})
        MERGE (source)-[r:IMPORTS]->(target)
        SET r.projectPath = rel.projectPath
        """)
    void createImportsRelations(@Param("relations") List<Map<String, Object>> relations);

    /**
     * 批量创建 REFERENCES 关系（codegraph references 边，回调注册合成）
     * 方向: (source:Method) -[:REFERENCES]-> (target:Method)
     * refType 标记来源（如 CALLBACK），用于区分未来其它 references 子类。
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (source:Method {nodeId: rel.sourceId})
        MATCH (target:Method {nodeId: rel.targetId})
        MERGE (source)-[r:REFERENCES]->(target)
        SET r.projectPath = rel.projectPath, r.refType = rel.refType
        """)
    void createReferencesRelations(@Param("relations") List<Map<String, Object>> relations);

    // ==================== 接口实现关系 (IMPLEMENTS) ====================

    /**
     * 批量创建 IMPLEMENTS 关系
     * 使用 UNWIND 批量创建接口实现关系
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (impl:Method)
        WHERE impl.className = rel.implementationName
          AND impl.projectPath IN $projectPaths
        MATCH (iface:Method)
        WHERE iface.className = rel.interfaceName
          AND iface.projectPath IN $projectPaths
          AND iface.methodName = impl.methodName
        WITH impl, iface, rel
        MERGE (impl)-[r:IMPLEMENTS]->(iface)
        SET r.projectPath = rel.projectPath, r.implType = rel.implType
        """)
    void createImplementsRelations(
        @Param("relations") List<Map<String, Object>> relations,
        @Param("projectPaths") List<String> projectPaths);

    /**
     * 统计项目的 IMPLEMENTS 关系数量
     */
    @Query("""
        MATCH (:Method)-[r:IMPLEMENTS]->(:Method)
        WHERE r.projectPath = $projectPath
        RETURN count(r)
        """)
    int countImplementsRelations(@Param("projectPath") String projectPath);

    /**
     * 查询接口的所有实现类
     */
    @Query("""
        MATCH (impl:Method)-[:IMPLEMENTS]->(iface:Method {className: $interfaceName})
        WHERE impl.projectPath IN $projectPaths
        RETURN DISTINCT impl.className AS implementationName
        """)
    List<String> findImplementationsByInterface(
        @Param("interfaceName") String interfaceName,
        @Param("projectPaths") List<String> projectPaths);

    /**
     * 查找实现某接口方法的所有实现类方法 nodeId
     * 用于调用链遍历：从接口方法跳转到实现类方法
     */
    @Query("""
        MATCH (impl:Method)-[:IMPLEMENTS]->(iface:Method {nodeId: $ifaceNodeId})
        RETURN impl.nodeId AS implNodeId
        """)
    List<String> findImplementationMethodsByInterfaceMethod(
        @Param("ifaceNodeId") String ifaceNodeId);

    /**
     * 查找实现某接口方法的 LOCAL 实现类方法 nodeId（排除 Feign 代理）
     * 用于调用链遍历：优先选择本地实现，避免通过 Feign 代理展开
     */
    @Query("""
        MATCH (impl:Method)-[r:IMPLEMENTS]->(iface:Method {nodeId: $ifaceNodeId})
        WHERE coalesce(r.implType, 'LOCAL') = 'LOCAL'
        RETURN impl.nodeId AS implNodeId
        """)
    List<String> findLocalImplementationMethods(@Param("ifaceNodeId") String ifaceNodeId);

    /**
     * 下游 Feign 桥接：从 FEIGN_PROXY 节点出发，通过共享接口找到 LOCAL 兄弟实现
     * 用于调用链遍历：当遇到 FeignClient 方法（无 CALLS 出边）时，
     * 两跳穿透到 ServiceImpl 方法继续遍历
     */
    @Query("""
        MATCH (feign:Method {nodeId: $nodeId})-[r1:IMPLEMENTS]->(iface:Method)
        WHERE r1.implType = 'FEIGN_PROXY'
        MATCH (local:Method)-[r2:IMPLEMENTS]->(iface)
        WHERE coalesce(r2.implType, 'LOCAL') = 'LOCAL'
          AND local.nodeId <> $nodeId
        RETURN local.nodeId AS implNodeId, iface.nodeId AS ifaceNodeId
        """)
    List<FeignBridgeTarget> findFeignBridgeTargets(@Param("nodeId") String nodeId);

    /**
     * 上游 Feign 桥接：从 LOCAL 实现出发，通过共享接口找到 FEIGN_PROXY 兄弟
     * 用于上游查询：从 ServiceImpl 反向穿透找到 FeignClient，继续上溯到 gw
     */
    @Query("""
        MATCH (local:Method {nodeId: $nodeId})-[r1:IMPLEMENTS]->(iface:Method)
        WHERE coalesce(r1.implType, 'LOCAL') = 'LOCAL'
        MATCH (feign:Method)-[r2:IMPLEMENTS]->(iface)
        WHERE r2.implType = 'FEIGN_PROXY'
          AND feign.nodeId <> $nodeId
        RETURN feign.nodeId AS feignNodeId, iface.nodeId AS ifaceNodeId
        """)
    List<FeignBridgeCaller> findFeignBridgeCallers(@Param("nodeId") String nodeId);

    // ==================== Dispatch 边物化（KG 生成阶段） ====================

    /**
     * 基于 IMPLEMENTS 边创建 IMPL_DISPATCH 类型的 CALLS 边。
     * 方向: (接口方法) -[:CALLS {callType:'IMPL_DISPATCH'}]-> (实现类方法)
     * 这样下游遍历直接跟 CALLS 边即可，无需 fallback 逻辑。
     * 对 FEIGN_PROXY 实现单独标记为 IMPL_DISPATCH_FEIGN。
     */
    @Query("""
        MATCH (impl:Method)-[r:IMPLEMENTS]->(iface:Method)
        WHERE r.projectPath = $projectPath
        MERGE (iface)-[c:CALLS]->(impl)
        ON CREATE SET c.callType = CASE
            WHEN r.implType = 'FEIGN_PROXY' THEN 'IMPL_DISPATCH_FEIGN'
            ELSE 'IMPL_DISPATCH'
          END,
          c.callLine = 0,
          c.projectPath = r.projectPath
        """)
    void createImplDispatchEdges(@Param("projectPath") String projectPath);

    /**
     * 基于 IMPLEMENTS 边创建 FEIGN_BRIDGE 类型的 CALLS 边。
     * 方向: (FeignClient方法) -[:CALLS {callType:'FEIGN_BRIDGE'}]-> (ServiceImpl方法)
     * 通过共享接口方法桥接: feign -[:IMPLEMENTS {FEIGN_PROXY}]-> iface <-[:IMPLEMENTS {LOCAL}]- local
     * 结果: feign → local 直连 CALLS 边，下游遍历自动穿透微服务边界。
     */
    @Query("""
        MATCH (feign:Method)-[r1:IMPLEMENTS]->(iface:Method)
        WHERE r1.implType = 'FEIGN_PROXY' AND r1.projectPath = $projectPath
        MATCH (local:Method)-[r2:IMPLEMENTS]->(iface)
        WHERE coalesce(r2.implType, 'LOCAL') = 'LOCAL'
          AND local.nodeId <> feign.nodeId
        MERGE (feign)-[c:CALLS]->(local)
        ON CREATE SET c.callType = 'FEIGN_BRIDGE',
          c.callLine = 0,
          c.bridgeType = 'FEIGN',
          c.projectPath = r1.projectPath
        """)
    void createFeignBridgeEdges(@Param("projectPath") String projectPath);

    /**
     * 按 callType 统计 CALLS 边数量
     * 用于验证 dispatch 边创建结果
     */
    @Query("""
        MATCH (:Method)-[r:CALLS]->(:Method)
        WHERE r.projectPath = $projectPath AND r.callType = $callType
        RETURN COUNT(r)
        """)
    long countCallsByType(@Param("projectPath") String projectPath, @Param("callType") String callType);

    /**
     * 统计项目的调用关系数量
     */
    @Query("""
        MATCH (:Method {projectPath: $projectPath})-[r:CALLS]->(:Method)
        RETURN COUNT(r)
        """)
    long countCallRelationsByProjectPath(@Param("projectPath") String projectPath);


    /**
     * 更新方法描述
     */
    @Query("""
        MATCH (m:Method {nodeId: $nodeId})
        SET m.description = $description
        """)
    void updateDescription(@Param("nodeId") String nodeId, @Param("description") String description);

    /**
     * 更新方法描述和双向量（描述向量 + 代码向量）
     * 用于新的多向量搜索架构
     */
    @Query("""
        MATCH (m:Method {nodeId: $nodeId})
        SET m.description = $description,
            m.descriptionEmbedding = $descriptionEmbedding,
            m.codeEmbedding = $codeEmbedding
        """)
    void updateDescriptionAndCodeEmbedding(
        @Param("nodeId") String nodeId,
        @Param("description") String description,
        @Param("descriptionEmbedding") List<Double> descriptionEmbedding,
        @Param("codeEmbedding") List<Double> codeEmbedding
    );

    /**
     * 仅更新双向量（P3 拆写：描述先落库，向量后落库，进程中断不重付 LLM 描述）
     */
    @Query("""
        MATCH (m:Method {nodeId: $nodeId})
        SET m.descriptionEmbedding = $descriptionEmbedding,
            m.codeEmbedding = $codeEmbedding
        """)
    void updateEmbeddings(
        @Param("nodeId") String nodeId,
        @Param("descriptionEmbedding") List<Double> descriptionEmbedding,
        @Param("codeEmbedding") List<Double> codeEmbedding
    );

    /**
     * 描述向量相似度查询 (使用余弦相似度)
     * 用于自然语言搜索
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath = $projectPath AND m.descriptionEmbedding IS NOT NULL AND size(m.descriptionEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.descriptionEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodNode> findByDescriptionVectorSimilarity(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 描述向量相似度查询 (带分数返回)
     * 用于自然语言搜索，返回节点和相似度分数
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath = $projectPath AND m.descriptionEmbedding IS NOT NULL AND size(m.descriptionEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.descriptionEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               similarity as score
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodWithScore> findByDescriptionVectorSimilarityWithScore(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 代码向量相似度查询 (使用余弦相似度)
     * 用于代码片段搜索
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath = $projectPath AND m.codeEmbedding IS NOT NULL AND size(m.codeEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.codeEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodNode> findByCodeVectorSimilarity(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 代码向量相似度查询 (带分数返回)
     * 用于代码片段搜索，返回节点和相似度分数
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath = $projectPath AND m.codeEmbedding IS NOT NULL AND size(m.codeEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.codeEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               similarity as score
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodWithScore> findByCodeVectorSimilarityWithScore(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 清除项目的所有描述和向量
     * 用于全量重新生成
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        SET m.description = null,
            m.descriptionEmbedding = null, m.codeEmbedding = null
        RETURN count(m) as clearedCount
        """)
    long clearDescriptionsAndEmbeddings(@Param("projectPath") String projectPath);

    /**
     * 按 nodeId 批量清空 description / descriptionEmbedding / codeEmbedding。
     * 用于全量-复用（REUSE）未命中分支：codeHash 变化的方法需重算向量，先显式清空旧向量，
     * 使 {@code VectorGenerationService} 断点续传（descriptionEmbedding == null）能捞起重算。
     */
    @Query("""
        UNWIND $nodeIds AS nodeId
        MATCH (m:Method {nodeId: nodeId})
        SET m.description = null,
            m.descriptionEmbedding = null,
            m.codeEmbedding = null
        """)
    void clearEmbeddingsByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 统计项目的描述数量
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.description IS NOT NULL
        RETURN count(m)
        """)
    long countWithDescription(@Param("projectPath") String projectPath);

    /**
     * 统计项目的描述向量数量
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NOT NULL
        RETURN count(m)
        """)
    long countWithDescriptionEmbedding(@Param("projectPath") String projectPath);

    /**
     * 统计项目的代码向量数量
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.codeEmbedding IS NOT NULL
        RETURN count(m)
        """)
    long countWithCodeEmbedding(@Param("projectPath") String projectPath);

    /**
     * 统计项目中缺失描述向量的方法数量
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NULL
        RETURN count(m)
        """)
    long countMissingDescriptionEmbedding(@Param("projectPath") String projectPath);

    /**
     * 查询项目中缺失描述向量的方法预览列表（最多返回 limit 条）
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.descriptionEmbedding IS NULL
        RETURN m{.nodeId, .className, .methodName, .signature} as item
        LIMIT $limit
        """)
    List<Map<String, Object>> findMissingDescriptionEmbedding(@Param("projectPath") String projectPath, @Param("limit") int limit);

    /**
     * Find all MethodNodes in project with empty description or descriptionEmbedding.
     * Used for incremental vector generation.
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath = $projectPath
        AND (m.description IS NULL OR m.description = '' OR m.descriptionEmbedding IS NULL)
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndDescriptionEmpty(@Param("projectPath") String projectPath);

    /**
     * 查询带关系属性的调用者
     * 返回调用者和关系属性
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method {nodeId: $nodeId})
        RETURN caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName, caller.signature as callerSignature,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CallerWithRelation> findCallersWithRelation(@Param("nodeId") String nodeId);

    /**
     * 查询带关系属性的被调用者
     * 返回被调用者和关系属性
     */
    @Query("""
        MATCH (caller:Method {nodeId: $nodeId})-[r:CALLS]->(callee:Method)
        RETURN callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName, callee.signature as calleeSignature,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CalleeWithRelation> findCalleesWithRelation(@Param("nodeId") String nodeId);

    /**
     * 查询项目的所有调用关系（带属性）
     */
    @Query("""
        MATCH (caller:Method {projectPath: $projectPath})-[r:CALLS]->(callee:Method)
        RETURN caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName,
               callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CallRelationWithNodes> findAllCallRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 按 bridgeType 统计调用关系数量
     */
    @Query("""
        MATCH (:Method {projectPath: $projectPath})-[r:CALLS]->(:Method)
        WHERE r.bridgeType = $bridgeType
        RETURN COUNT(r)
        """)
    long countByBridgeType(@Param("projectPath") String projectPath, @Param("bridgeType") String bridgeType);

    /**
     * 按 bridgeType 查询调用关系
     */
    @Query("""
        MATCH (caller:Method {projectPath: $projectPath})-[r:CALLS]->(callee:Method)
        WHERE r.bridgeType = $bridgeType
        RETURN caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName,
               callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CallRelationWithNodes> findByBridgeType(@Param("projectPath") String projectPath, @Param("bridgeType") String bridgeType);

    /**
     * 根据 nodeId 删除方法节点
     */
    @Query("""
        MATCH (m:Method {nodeId: $nodeId})
        DETACH DELETE m
        """)
    void deleteByNodeId(@Param("nodeId") String nodeId);

    /**
     * 根据 filePath 和 projectPath 范围删除方法节点（用于增量刷新）
     * 使用 DETACH DELETE 同时移除节点及其所有关系（含向量等节点属性）
     */
    @Query("""
        MATCH (n:Method)
        WHERE n.filePath = $filePath
          AND n.projectPath = $projectPath
        DETACH DELETE n
        """)
    void detachDeleteByFilePathAndProjectPath(@Param("filePath") String filePath, @Param("projectPath") String projectPath);

    /**
     * 调用关系数据传输对象
     */
    record CallRelationData(
        String callerId,
        String calleeId,
        String callType,
        Integer callLine,
        String bridgeType,
        String sqlId,
        String targetService,
        String targetEndpoint
    ) {}

    /**
     * 调用者+关系 DTO
     */
    record CallerWithRelation(
        String callerId,
        String callerClassName,
        String callerMethodName,
        String callerSignature,
        String callType,
        Integer callLine,
        String bridgeType,
        String sqlId,
        String targetService,
        String targetEndpoint
    ) {}

    /**
     * 被调用者+关系 DTO
     */
    record CalleeWithRelation(
        String calleeId,
        String calleeClassName,
        String calleeMethodName,
        String calleeSignature,
        String callType,
        Integer callLine,
        String bridgeType,
        String sqlId,
        String targetService,
        String targetEndpoint
    ) {}

    /**
     * 完整调用关系 DTO（包含两端节点信息）
     */
    record CallRelationWithNodes(
        String callerId,
        String callerClassName,
        String callerMethodName,
        String calleeId,
        String calleeClassName,
        String calleeMethodName,
        String callType,
        Integer callLine,
        String bridgeType,
        String sqlId,
        String targetService,
        String targetEndpoint
    ) {}

    // ==================== 图遍历查询（性能优化） ====================

    /**
     * 图遍历结果 DTO
     */
    record GraphTraversalResult(
        String nodeId,
        String className,
        String methodName,
        String signature,
        String filePath,
        Integer startLine,
        Integer depth,
        String description
    ) {
        /** 便捷构造函数：description 可缺省 */
        public GraphTraversalResult(String nodeId, String className, String methodName,
                                    String signature, String filePath, Integer startLine,
                                    Integer depth) {
            this(nodeId, className, methodName, signature, filePath, startLine, depth, null);
        }
    }

    /**
     * 图遍历边结果 DTO
     */
    record GraphEdgeResult(
        String sourceId,
        String targetId,
        String callType,
        Integer callLine
    ) {}

    /**
     * 根据入口Key获取完整调用链的所有节点（单次Neo4j图遍历）
     * 使用Neo4j原生图遍历，性能远优于多次查询
     * 注意：Neo4j 不允许在变长关系长度中使用参数，固定上限 20，再用 WHERE 过滤实际深度。
     */
    @Query("""
        MATCH (ep:EntryPoint {entryKey: $entryKey, projectPath: $projectPath})
        WITH ep.methodNodeId as entryMethodId
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH path = (entry)-[:CALLS*0..20]->(m:Method)
        WHERE length(path) <= $maxDepth
        RETURN DISTINCT m.nodeId as nodeId, m.className as className,
               m.methodName as methodName, m.signature as signature,
               m.filePath as filePath, m.startLine as startLine,
               m.description as description, length(path) as depth
        ORDER BY depth, nodeId
        """)
    List<GraphTraversalResult> getCallChainNodesByEntryKey(
        @Param("entryKey") String entryKey,
        @Param("projectPath") String projectPath,
        @Param("maxDepth") int maxDepth
    );

    /**
     * 根据入口Key获取调用链的所有边（单次Neo4j图遍历）
     * 注意：Neo4j 不允许在变长关系长度中使用参数，固定上限 20，再用 WHERE 过滤实际深度。
     */
    @Query("""
        MATCH (ep:EntryPoint {entryKey: $entryKey, projectPath: $projectPath})
        WITH ep.methodNodeId as entryMethodId
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH path = (entry)-[:CALLS*1..20]->(method:Method)
        WHERE length(path) <= $maxDepth
        UNWIND relationships(path) as r
        RETURN DISTINCT startNode(r).nodeId as sourceId,
               endNode(r).nodeId as targetId,
               r.callType as callType, r.callLine as callLine
        """)
    List<GraphEdgeResult> getCallChainEdgesByEntryKey(
        @Param("entryKey") String entryKey,
        @Param("projectPath") String projectPath,
        @Param("maxDepth") int maxDepth
    );

    // ==================== 调用链统计查询 ====================

    /**
     * 统计从入口点可达的方法总数
     * 用于替代 PostgreSQL 的 callChainCount
     */
    @Query("""
        MATCH (ep:EntryPoint {projectPath: $projectPath})
        WITH ep.methodNodeId as entryMethodId
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH (entry)-[:CALLS*0..50]->(m:Method)
        RETURN COUNT(DISTINCT m) as count
        """)
    long countReachableMethodsFromEntryPoints(@Param("projectPath") String projectPath);

    /**
     * [批量聚合] 按多项目路径列表统计入口点可达的方法数（Cypher IN）。
     * 调用方需先用 PathUtils.normalize 把所有路径规范化为正斜杠格式。
     *
     * @deprecated 2026-12-30 PERF-1：{@code CALLS*0..50} 在环图上会指数级展开路径，
     * 请改用 {@code CallChainReachability.countReachableMethods}（按层 BFS + visited 去重）。
     */
    @Deprecated
    @Query("""
        MATCH (ep:EntryPoint)
        WHERE ep.projectPath IN $projectPaths
        WITH ep.methodNodeId as entryMethodId
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH (entry)-[:CALLS*0..50]->(m:Method)
        RETURN COUNT(DISTINCT m) as count
        """)
    long countReachableMethodsFromEntryPointsByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 查找调用指定方法的所有入口点（反向图遍历）
     * 用于 getCallChainsAffecting 方法
     */
    @Query("""
        MATCH (ep:EntryPoint {projectPath: $projectPath})
        WITH ep.methodNodeId as entryMethodId, ep.entryId as entryId,
             ep.entryType as entryType, ep.entryKey as entryKey
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH path = (entry)-[:CALLS*]->(target:Method {nodeId: $nodeId})
        RETURN DISTINCT entryId, entryType, entryKey
        """)
    List<EntryPointInfo> findEntryPointsCallingMethod(
        @Param("nodeId") String nodeId,
        @Param("projectPath") String projectPath
    );

    /**
     * Feign 桥接目标 DTO
     * 从 FEIGN_PROXY 实现通过共享接口找到 LOCAL 实现
     */
    record FeignBridgeTarget(
        String implNodeId,
        String ifaceNodeId
    ) {}

    /**
     * Feign 桥接调用者 DTO
     * 从 LOCAL 实现通过共享接口找到 FEIGN_PROXY 兄弟（用于上游查询）
     */
    record FeignBridgeCaller(
        String feignNodeId,
        String ifaceNodeId
    ) {}

    /**
     * 入口点信息 DTO
     */
    record EntryPointInfo(
        String entryId,
        String entryType,
        String entryKey
    ) {}

    /**
     * 跨服务的入口点信息 DTO：入口可能在别的项目/微服务里，带上所属项目与服务名
     */
    record CrossServiceEntryPointInfo(
        String entryId,
        String entryType,
        String entryKey,
        String projectPath,
        String serviceName,
        String methodNodeId
    ) {}

    /**
     * 获取所有不同的项目路径
     * 用于替代旧的 callchain/projects 接口
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IS NOT NULL
        RETURN DISTINCT m.projectPath as projectPath
        ORDER BY projectPath
        """)
    List<String> findDistinctProjectPaths();

    /**
     * Find distinct projectPaths that contain methods belonging to the given className.
     * Used to resolve real Neo4j projectPaths from LLM-provided class names or file paths.
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.className STARTS WITH $className
           OR m.className = $className
        RETURN DISTINCT m.projectPath as projectPath
        ORDER BY projectPath
        """)
    List<String> findProjectPathsByClassName(@Param("className") String className);

    /**
     * Find distinct projectPaths where the given path starts with projectPath,
     * or projectPath starts with the given path.
     * Handles file paths that are deeper than the stored projectPath.
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IS NOT NULL
          AND ($path STARTS WITH m.projectPath
               OR m.projectPath STARTS WITH $path)
        RETURN DISTINCT m.projectPath as projectPath
        ORDER BY SIZE(m.projectPath) DESC
        LIMIT 5
        """)
    List<String> findProjectPathsByPathPrefix(@Param("path") String path);

    /**
     * 获取所有已图谱化的项目路径列表
     * 用于日志分析配置下拉选择
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IS NOT NULL
        RETURN DISTINCT m.projectPath as projectPath
        ORDER BY projectPath
        """)
    List<String> findAllGraphedProjectPaths();

    /**
     * 获取项目路径下所有不同的类名
     * 用于替代旧的 callchain/classes 接口
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.className IS NOT NULL
        RETURN DISTINCT m.className as className
        ORDER BY className
        """)
    List<String> findDistinctClassNamesByProjectPath(@Param("projectPath") String projectPath);

    // ==================== 多策略路由搜索查询 ====================

    /**
     * 根据项目路径和类名模糊匹配
     * 用于 CLASS_NAME 查询类型
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.className CONTAINS $className
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndClassNameContaining(
        @Param("projectPath") String projectPath,
        @Param("className") String className
    );

    /**
     * 根据项目路径、类名精确匹配和方法名精确匹配
     * 用于 FULL_QUALIFIED_NAME 查询类型
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath, className: $className, methodName: $methodName})
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndClassNameAndMethodName(
        @Param("projectPath") String projectPath,
        @Param("className") String className,
        @Param("methodName") String methodName
    );

    /**
     * 根据项目路径、类名、方法名、签名精确匹配
     * 用于增量刷新时精确查找方法节点
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath, className: $className, methodName: $methodName, signature: $signature})
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               m.descriptionEmbedding as descriptionEmbedding, m.codeEmbedding as codeEmbedding
        """)
    Optional<MethodNode> findByProjectPathAndClassNameAndMethodNameAndSignature(
        @Param("projectPath") String projectPath,
        @Param("className") String className,
        @Param("methodName") String methodName,
        @Param("signature") String signature
    );

    /**
     * 根据项目路径和文件路径查询所有方法节点
     * 使用 CONTAINS 匹配以处理路径格式差异（正斜杠/反斜杠、绝对/相对路径）
     * 用于增量刷新时获取变更文件中的所有旧节点
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.filePath = $filePath OR m.filePath CONTAINS $filePath OR $filePath CONTAINS m.filePath
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               m.descriptionEmbedding as descriptionEmbedding, m.codeEmbedding as codeEmbedding
        """)
    List<MethodNode> findByProjectPathAndFilePath(
        @Param("projectPath") String projectPath,
        @Param("filePath") String filePath
    );

    /**
     * 查询指定节点的 incoming CALLS 关系（哪些方法调用了这些节点）
     * 用于增量刷新时重建跨文件的调用关系
     */
    @Query("""
        UNWIND $nodeIds AS nodeId
        MATCH (caller:Method)-[c:CALLS]->(callee:Method {nodeId: nodeId})
        RETURN callee.nodeId as calleeId, caller.nodeId as callerId, c.callType as callType, c.callLine as callLine
        """)
    List<Map<String, Object>> findIncomingCallsByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 批量根据 nodeId 删除方法节点
     * 用于增量刷新时批量删除变更的节点
     */
    @Query("""
        UNWIND $nodeIds AS nodeId
        MATCH (m:Method {nodeId: nodeId})
        DETACH DELETE m
        """)
    void deleteByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 根据项目路径和方法名模糊匹配
     * 用于 METHOD_NAME 查询类型
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.methodName CONTAINS $methodName
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndMethodNameContaining(
        @Param("projectPath") String projectPath,
        @Param("methodName") String methodName
    );

    /**
     * 在方法体和注释中搜索包含指定注解的方法
     * 用于 ANNOTATION 查询类型
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE (m.methodBody IS NOT NULL AND m.methodBody CONTAINS $annotation)
           OR (m.comment IS NOT NULL AND m.comment CONTAINS $annotation)
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndAnnotation(
        @Param("projectPath") String projectPath,
        @Param("annotation") String annotation
    );

    /**
     * 在抛出异常或捕获异常中搜索包含指定异常类型的方法
     * 用于 EXCEPTION_TYPE 查询类型
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE any(ex IN m.thrownExceptions WHERE ex CONTAINS $exceptionType)
           OR any(ex IN m.caughtExceptions WHERE ex CONTAINS $exceptionType)
        RETURN m
        """)
    List<MethodNode> findByProjectPathAndExceptionType(
        @Param("projectPath") String projectPath,
        @Param("exceptionType") String exceptionType
    );

    /**
     * 描述向量相似度查询 (使用 Neo4j 向量索引)
     * 用于 NATURAL_LANGUAGE 查询类型（向量索引可用时）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_description_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath = $projectPath AND score >= $threshold
          AND (m.archived IS NULL OR m.archived = false)
        RETURN m
        ORDER BY score DESC
        """)
    List<MethodNode> findByDescriptionVectorIndex(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 描述向量相似度查询 (使用 Neo4j 向量索引，带分数返回)
     * 用于 NATURAL_LANGUAGE 查询类型（向量索引可用时），返回节点和相似度分数
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_description_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath = $projectPath AND score >= $threshold
          AND (m.archived IS NULL OR m.archived = false)
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               score
        ORDER BY score DESC
        """)
    List<MethodWithScore> findByDescriptionVectorIndexWithScore(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 代码向量相似度查询 (使用 Neo4j 向量索引)
     * 用于 CODE_SNIPPET 查询类型（向量索引可用时）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_code_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath = $projectPath AND score >= $threshold
          AND (m.archived IS NULL OR m.archived = false)
        RETURN m
        ORDER BY score DESC
        """)
    List<MethodNode> findByCodeVectorIndex(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 代码向量相似度查询 (使用 Neo4j 向量索引，带分数返回)
     * 用于 CODE_SNIPPET 查询类型（向量索引可用时），返回节点和相似度分数
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_code_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath = $projectPath AND score >= $threshold
          AND (m.archived IS NULL OR m.archived = false)
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               score
        ORDER BY score DESC
        """)
    List<MethodWithScore> findByCodeVectorIndexWithScore(
        @Param("projectPath") String projectPath,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 根据入口点的 methodNodeId 查询关联的方法节点
     * 用于 HTTP_URI 查询类型的后续关联
     */
    @Query("""
        MATCH (ep:EntryPoint {projectPath: $projectPath})
        WHERE ep.methodNodeId = $methodNodeId
        WITH ep
        MATCH (m:Method {nodeId: $methodNodeId})
        RETURN m
        """)
    Optional<MethodNode> findMethodByEntryPointMethodNodeId(
        @Param("projectPath") String projectPath,
        @Param("methodNodeId") String methodNodeId
    );

    // ==================== 批量上下文查询（N+1 问题优化） ====================

    /**
     * 批量查询调用者（带关系属性）
     * 返回 Map<nodeId, List<CallerWithRelation>>
     * 用于 buildSearchResultItems 批量获取调用者摘要
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method)
        WHERE callee.nodeId IN $nodeIds
        RETURN callee.nodeId as targetNodeId,
               caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName, caller.signature as callerSignature,
               r.callType as callType, r.callLine as callLine
        """)
    List<CallerWithRelationByTarget> findCallersByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 批量查询被调用者（带关系属性）
     * 返回 Map<nodeId, List<CalleeWithRelation>>
     * 用于 buildSearchResultItems 批量获取被调用者摘要
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method)
        WHERE caller.nodeId IN $nodeIds
        RETURN caller.nodeId as sourceNodeId,
               callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName, callee.signature as calleeSignature,
               r.callType as callType, r.callLine as callLine
        """)
    List<CalleeWithRelationBySource> findCalleesByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * 调用者批量查询结果 DTO（包含目标节点ID）
     */
    record CallerWithRelationByTarget(
        String targetNodeId,
        String callerId,
        String callerClassName,
        String callerMethodName,
        String callerSignature,
        String callType,
        Integer callLine
    ) {}

    /**
     * 被调用者批量查询结果 DTO（包含源节点ID）
     */
    record CalleeWithRelationBySource(
        String sourceNodeId,
        String calleeId,
        String calleeClassName,
        String calleeMethodName,
        String calleeSignature,
        String callType,
        Integer callLine
    ) {}

    /**
     * 向量搜索结果 DTO (包含方法节点和相似度分数)
     * 注意：不包含 descriptionEmbedding/codeEmbedding 字段，避免 Spring Data Neo4j
     * DTO 映射路径 (AdditionalTypes.asFloatArray → asFloat → asString) 对 Neo4j 原生
     * FLOAT 列表无法 coerce 为 String 的 bug。向量字段在搜索结果中也无下游用途。
     */
    record MethodWithScore(
        String nodeId,
        String className,
        String methodName,
        String signature,
        String filePath,
        Integer startLine,
        Integer endLine,
        Integer complexity,
        List<String> thrownExceptions,
        List<String> caughtExceptions,
        String methodBody,
        String projectPath,
        String serviceName,
        String comment,
        String description,
        Double score
    ) {
        /**
         * 转换为 MethodNode 对象
         */
        public MethodNode toMethodNode() {
            return MethodNode.builder()
                    .nodeId(nodeId)
                    .className(className)
                    .methodName(methodName)
                    .signature(signature)
                    .filePath(filePath)
                    .startLine(startLine)
                    .endLine(endLine)
                    .complexity(complexity)
                    .thrownExceptions(thrownExceptions)
                    .caughtExceptions(caughtExceptions)
                    .methodBody(methodBody)
                    .projectPath(projectPath)
                    .serviceName(serviceName)
                    .comment(comment)
                    .description(description)
                    .build();
        }
    }

    // ==================== ByProjectPaths 重载 (多项目范围检索) ====================

    /**
     * 按项目路径列表查询所有方法节点（2026-12-30 性能采样治理：不加载两个嵌入向量，口径同 {@link #findByNodeId}）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 按项目路径列表 + 类名模糊匹配
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.className CONTAINS $className
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndClassNameContaining(
        @Param("projectPaths") List<String> projectPaths,
        @Param("className") String className
    );

    /**
     * 按项目路径列表 + 方法名模糊匹配（2026-12-30 PERF-2：projectPath 过滤下推到 Cypher，
     * 投影排除 descriptionEmbedding/codeEmbedding——原 RETURN m 会把 4096 维向量一起拉回 Java）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.methodName CONTAINS $methodName
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndMethodNameContaining(
        @Param("projectPaths") List<String> projectPaths,
        @Param("methodName") String methodName
    );

    /**
     * 按项目路径列表 + 类名/方法名精确
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.className = $className AND m.methodName = $methodName
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndClassNameAndMethodName(
        @Param("projectPaths") List<String> projectPaths,
        @Param("className") String className,
        @Param("methodName") String methodName
    );

    /**
     * 按项目路径列表 + 类名精确
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.className = $className
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndClassName(
        @Param("projectPaths") List<String> projectPaths,
        @Param("className") String className
    );

    /**
     * 按项目路径列表搜索注解/装饰器（2026-12-30 PERF-2：投影排除向量，原 RETURN m 会拉回 4096 维向量）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND ((m.methodBody IS NOT NULL AND m.methodBody CONTAINS $annotation)
               OR (m.comment IS NOT NULL AND m.comment CONTAINS $annotation))
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndAnnotation(
        @Param("projectPaths") List<String> projectPaths,
        @Param("annotation") String annotation
    );

    /**
     * 按项目路径列表搜索异常类型（2026-12-30 PERF-2：投影排除向量）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND (any(ex IN m.thrownExceptions WHERE ex CONTAINS $exceptionType)
               OR any(ex IN m.caughtExceptions WHERE ex CONTAINS $exceptionType))
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.language as language, m.framework as framework, m.serviceName as serviceName,
               m.comment as comment, m.description as description, m.codeHash as codeHash,
               m.packageName as packageName, m.inDegree as inDegree, m.outDegree as outDegree,
               m.communityId as communityId, m.riskScore as riskScore
        """)
    List<MethodNode> findByProjectPathsAndExceptionType(
        @Param("projectPaths") List<String> projectPaths,
        @Param("exceptionType") String exceptionType
    );

    /**
     * 描述向量相似度（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.descriptionEmbedding IS NOT NULL
          AND size(m.descriptionEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.descriptionEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodNode> findByDescriptionVectorSimilarityByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") float[] embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 描述向量相似度（按项目路径列表，带分数）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.descriptionEmbedding IS NOT NULL
          AND size(m.descriptionEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.descriptionEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               similarity as score
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodWithScore> findByDescriptionVectorSimilarityWithScoreByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") float[] embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 代码向量相似度（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.codeEmbedding IS NOT NULL
          AND size(m.codeEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.codeEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodNode> findByCodeVectorSimilarityByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") float[] embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 代码向量相似度（按项目路径列表，带分数）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.codeEmbedding IS NOT NULL
          AND size(m.codeEmbedding) = size($embedding)
        WITH m, vector.similarity.cosine(m.codeEmbedding, $embedding) AS similarity
        WHERE similarity >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               similarity as score
        ORDER BY similarity DESC
        LIMIT $limit
        """)
    List<MethodWithScore> findByCodeVectorSimilarityWithScoreByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") float[] embedding,
        @Param("threshold") double threshold,
        @Param("limit") int limit
    );

    /**
     * 描述向量索引（按项目路径列表）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_description_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath IN $projectPaths AND score >= $threshold
        RETURN m
        ORDER BY score DESC
        """)
    List<MethodNode> findByDescriptionVectorIndexByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 描述向量索引（按项目路径列表，带分数）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_description_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath IN $projectPaths AND score >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               score
        ORDER BY score DESC
        """)
    List<MethodWithScore> findByDescriptionVectorIndexWithScoreByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 代码向量索引（按项目路径列表）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_code_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath IN $projectPaths AND score >= $threshold
        RETURN m
        ORDER BY score DESC
        """)
    List<MethodNode> findByCodeVectorIndexByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 代码向量索引（按项目路径列表，带分数）
     */
    @Query("""
        CALL db.index.vector.queryNodes('method_code_vector_index', $topK, $embedding)
        YIELD node AS m, score
        WHERE m.projectPath IN $projectPaths AND score >= $threshold
        RETURN m.nodeId as nodeId, m.className as className, m.methodName as methodName,
               m.signature as signature, m.filePath as filePath, m.startLine as startLine,
               m.endLine as endLine, m.complexity as complexity, m.thrownExceptions as thrownExceptions,
               m.caughtExceptions as caughtExceptions, m.methodBody as methodBody, m.projectPath as projectPath,
               m.serviceName as serviceName, m.comment as comment, m.description as description,
               score
        ORDER BY score DESC
        """)
    List<MethodWithScore> findByCodeVectorIndexWithScoreByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("embedding") List<Double> embedding,
        @Param("threshold") double threshold,
        @Param("topK") int topK
    );

    /**
     * 入口点 methodNodeId 关联方法（按项目路径列表）
     * 用于 HTTP_URI 反查
     */
    @Query("""
        MATCH (ep:EntryPoint)
        WHERE ep.projectPath IN $projectPaths
          AND ep.methodNodeId = $methodNodeId
        WITH ep
        MATCH (m:Method {nodeId: $methodNodeId})
        RETURN m
        """)
    Optional<MethodNode> findMethodByEntryPointMethodNodeIdByProjectPaths(
        @Param("projectPaths") List<String> projectPaths,
        @Param("methodNodeId") String methodNodeId
    );

    /**
     * 类名 distinct（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.className IS NOT NULL
        RETURN DISTINCT m.className as className
        ORDER BY className
        """)
    List<String> findDistinctClassNamesByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 分页查询类名 distinct（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths AND m.className IS NOT NULL
        RETURN DISTINCT m.className as className
        ORDER BY className
        SKIP $skip LIMIT $limit
        """)
    List<String> findDistinctClassNamesByProjectPathsPaged(
        @Param("projectPaths") List<String> projectPaths,
        @Param("skip") long skip,
        @Param("limit") int limit
    );

    /**
     * 统计类名 distinct 数量（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths AND m.className IS NOT NULL
        RETURN count(DISTINCT m.className)
        """)
    long countDistinctClassNamesByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 分页按关键字查询类名 distinct（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths AND m.className IS NOT NULL
          AND m.className CONTAINS $keyword
        RETURN DISTINCT m.className as className
        ORDER BY className
        SKIP $skip LIMIT $limit
        """)
    List<String> findDistinctClassNamesByProjectPathsAndKeywordPaged(
        @Param("projectPaths") List<String> projectPaths,
        @Param("keyword") String keyword,
        @Param("skip") long skip,
        @Param("limit") int limit
    );

    /**
     * 按关键字统计类名 distinct 数量（按项目路径列表）
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths AND m.className IS NOT NULL
          AND m.className CONTAINS $keyword
        RETURN count(DISTINCT m.className)
        """)
    long countDistinctClassNamesByProjectPathsAndKeyword(
        @Param("projectPaths") List<String> projectPaths,
        @Param("keyword") String keyword
    );

    // ==================== 批量多项目查询（N+1 优化） ====================

    /**
     * 批量查询多个项目的调用关系
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method)
        WHERE caller.projectPath IN $projectPaths
        RETURN caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName,
               callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CallRelationWithNodes> findAllCallRelationsByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 批量按桥接类型查询多个项目的调用关系
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method)
        WHERE caller.projectPath IN $projectPaths AND r.bridgeType = $bridgeType
        RETURN caller.nodeId as callerId, caller.className as callerClassName,
               caller.methodName as callerMethodName,
               callee.nodeId as calleeId, callee.className as calleeClassName,
               callee.methodName as calleeMethodName,
               r.callType as callType, r.callLine as callLine, r.bridgeType as bridgeType,
               r.sqlId as sqlId, r.targetService as targetService, r.targetEndpoint as targetEndpoint
        """)
    List<CallRelationWithNodes> findByBridgeTypeAndProjectPaths(@Param("projectPaths") List<String> projectPaths, @Param("bridgeType") String bridgeType);

    /**
     * 批量统计多个项目的调用关系数量
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(callee:Method)
        WHERE caller.projectPath IN $projectPaths
        RETURN COUNT(r)
        """)
    long countCallRelationsByProjectPaths(@Param("projectPaths") List<String> projectPaths);

    /**
     * 批量按桥接类型统计多个项目的调用关系数量
     */
    @Query("""
        MATCH (caller:Method)-[r:CALLS]->(:Method)
        WHERE caller.projectPath IN $projectPaths AND r.bridgeType = $bridgeType
        RETURN COUNT(r)
        """)
    long countByBridgeTypeAndProjectPaths(@Param("projectPaths") List<String> projectPaths, @Param("bridgeType") String bridgeType);

    /**
     * 批量查询多个项目中调用指定方法的入口点
     */
    @Query("""
        MATCH (ep:EntryPoint)
        WHERE ep.projectPath IN $projectPaths
        WITH ep.methodNodeId as entryMethodId, ep.entryId as entryId,
             ep.entryType as entryType, ep.entryKey as entryKey
        MATCH (entry:Method {nodeId: entryMethodId})
        MATCH path = (entry)-[:CALLS*]->(target:Method {nodeId: $nodeId})
        RETURN DISTINCT entryId, entryType, entryKey
        """)
    List<EntryPointInfo> findEntryPointsCallingMethodByPaths(
        @Param("nodeId") String nodeId,
        @Param("projectPaths") List<String> projectPaths
    );

    /**
     * 调用到指定方法的入口点，跨服务版：路径可以走 CALLS_REMOTE——别的微服务隔着 Feign / Dubbo / HTTP / MQ
     * 调进来的入口也算受影响，入口不限定在 projectPaths 里。
     * 从目标方法反向找全部祖先再关联入口（而不是从每个入口出发做变长遍历）；目标方法自己就是入口时也算。
     */
    @Query("""
        MATCH (anc:Method)-[:CALLS|CALLS_REMOTE*1..40]->(target:Method {nodeId: $nodeId})
        WITH collect(DISTINCT anc.nodeId) AS ancestors
        MATCH (ep:EntryPoint)
        WHERE ep.methodNodeId IN ancestors OR ep.methodNodeId = $nodeId
        RETURN DISTINCT ep.entryId AS entryId, ep.entryType AS entryType, ep.entryKey AS entryKey,
               ep.projectPath AS projectPath, ep.microService AS serviceName, ep.methodNodeId AS methodNodeId
        """)
    List<CrossServiceEntryPointInfo> findEntryPointsCallingMethodCrossService(@Param("nodeId") String nodeId);

    // ==================== 类继承关系 (EXTENDS) ====================

    /**
     * 批量创建 EXTENDS 关系（子类 -> 父类）
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (sub:Method)
        WHERE sub.className = rel.subclass AND sub.projectPath IN $projectPaths
        MATCH (sup:Method)
        WHERE sup.className = rel.superclass AND sup.projectPath IN $projectPaths
        WITH sub, sup, rel
        MERGE (sub)-[e:EXTENDS]->(sup)
        SET e.projectPath = rel.projectPath
        """)
    void createExtendsRelations(
        @Param("relations") List<Map<String, Object>> relations,
        @Param("projectPaths") List<String> projectPaths
    );

    /**
     * 统计项目的 EXTENDS 关系数量
     */
    @Query("""
        MATCH (:Method)-[e:EXTENDS]->(:Method)
        WHERE e.projectPath = $projectPath
        RETURN count(e)
        """)
    int countExtendsRelations(@Param("projectPath") String projectPath);

    // ==================== 方法重写关系 (OVERRIDE) ====================

    /**
     * 批量创建 OVERRIDE 关系（子类方法 -> 父类方法）
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (sub:Method)
        WHERE sub.className = rel.subclass
          AND sub.methodName = rel.methodName
          AND sub.projectPath IN $projectPaths
        MATCH (sup:Method)
        WHERE sup.className = rel.superclass
          AND sup.methodName = rel.methodName
          AND sup.projectPath IN $projectPaths
        WITH sub, sup, rel
        MERGE (sub)-[o:OVERRIDE]->(sup)
        SET o.projectPath = rel.projectPath
        """)
    void createOverrideRelations(
        @Param("relations") List<Map<String, Object>> relations,
        @Param("projectPaths") List<String> projectPaths
    );

    /**
     * 统计项目的 OVERRIDE 关系数量
     */
    @Query("""
        MATCH (:Method)-[o:OVERRIDE]->(:Method)
        WHERE o.projectPath = $projectPath
        RETURN count(o)
        """)
    int countOverrideRelations(@Param("projectPath") String projectPath);

    // ==================== 代理类关系 (PROXY) ====================

    /**
     * 批量创建 PROXY 关系（代理类 -> 被代理类）
     */
    @Query("""
        UNWIND $relations AS rel
        MATCH (proxy:Method)
        WHERE proxy.className = rel.proxyClass
          AND proxy.projectPath IN $projectPaths
        MATCH (target:Method)
        WHERE target.className = rel.targetClass
          AND target.projectPath IN $projectPaths
        WITH proxy, target, rel
        MERGE (proxy)-[p:PROXY]->(target)
        SET p.projectPath = rel.projectPath, p.proxyType = rel.proxyType
        """)
    void createProxyRelations(
        @Param("relations") List<Map<String, Object>> relations,
        @Param("projectPaths") List<String> projectPaths
    );

    /**
     * 统计项目的 PROXY 关系数量
     */
    @Query("""
        MATCH (:Method)-[p:PROXY]->(:Method)
        WHERE p.projectPath = $projectPath
        RETURN count(p)
        """)
    int countProxyRelations(@Param("projectPath") String projectPath);

    // ==================== 清理项目数据方法 ====================

    /**
     * 删除项目的 IMPLEMENTS 关系
     */
    @Query("""
        MATCH ()-[r:IMPLEMENTS]->() WHERE r.projectPath = $projectPath
        DELETE r
        """)
    void deleteImplementsRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 删除项目的 EXTENDS 关系
     */
    @Query("""
        MATCH ()-[r:EXTENDS]->() WHERE r.projectPath = $projectPath
        DELETE r
        """)
    void deleteExtendsRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 删除项目的 OVERRIDE 关系
     */
    @Query("""
        MATCH ()-[r:OVERRIDE]->() WHERE r.projectPath = $projectPath
        DELETE r
        """)
    void deleteOverrideRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 删除项目的 PROXY 关系
     */
    @Query("""
        MATCH ()-[r:PROXY]->() WHERE r.projectPath = $projectPath
        DELETE r
        """)
    void deleteProxyRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 删除指定方法节点的 outgoing CALLS 关系（用于增量刷新）
     */
    @Query("""
        UNWIND $nodeIds AS nodeId
        MATCH (m:Method {nodeId: nodeId})
        MATCH (m)-[r:CALLS]->()
        DELETE r
        """)
    void deleteOutgoingCallsByNodeIds(@Param("nodeIds") List<String> nodeIds);

    /**
     * Delete incoming CALLS edges pointing to nodes from deleted files.
     * This handles reverse dependencies - unchanged methods calling changed methods.
     *
     * Query: MATCH (m:Method)-[c:CALLS]->(target:Method)
     *        WHERE target.filePath IN $deletedFilePaths
     *        AND m.filePath NOT IN $deletedFilePaths
     *        DELETE c
     */
    @Query("""
        MATCH (m:Method)-[c:CALLS]->(target:Method)
        WHERE ANY(path IN $deletedFilePaths WHERE
            target.filePath = path OR
            target.filePath CONTAINS path OR
            path CONTAINS target.filePath)
        AND NOT ANY(path IN $deletedFilePaths WHERE
            m.filePath = path OR
            m.filePath CONTAINS path OR
            path CONTAINS m.filePath)
        AND m.projectPath = $projectPath
        DELETE c
        """)
    void deleteIncomingCallsToDeletedFiles(
        @Param("deletedFilePaths") List<String> deletedFilePaths,
        @Param("projectPath") String projectPath);

    /**
     * Delete all dispatch-typed CALLS edges for a project.
     * Used before incremental rebuild of IMPL_DISPATCH / FEIGN_BRIDGE edges.
     */
    @Query("""
        MATCH ()-[c:CALLS]->()
        WHERE c.projectPath = $projectPath
          AND c.callType IN ['IMPL_DISPATCH', 'IMPL_DISPATCH_FEIGN', 'FEIGN_BRIDGE']
        DELETE c
        """)
    void deleteDispatchCallsByProject(@Param("projectPath") String projectPath);

    /**
     * 删除项目下所有 CALLS 边（caller 属于该项目）。
     * 用于全量-复用（REUSE）构建：删边保留 Method 节点，再全量重建边。
     * CALLS 边本身无 projectPath 属性，按 caller 端点的 projectPath 匹配。
     */
    @Query("""
        MATCH (a:Method {projectPath: $projectPath})-[r:CALLS]->(b:Method)
        DELETE r
        """)
    void deleteCallRelationsByProjectPath(@Param("projectPath") String projectPath);

    /**
     * 根据类名、方法名、签名和项目路径查询 nodeId
     * 用于增量刷新时跨文件调用关系的 callee nodeId 查询
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.className = $className
          AND m.methodName = $methodName
          AND m.signature = $signature
          AND m.projectPath = $projectPath
        RETURN m.nodeId
        LIMIT 1
        """)
    String findNodeIdByClassNameAndMethodNameAndSignatureAndProjectPath(
            @Param("className") String className,
            @Param("methodName") String methodName,
            @Param("signature") String signature,
            @Param("projectPath") String projectPath);

    /**
     * 根据类名、方法名和项目路径查询 nodeId（不精确匹配签名）
     * 用于跨文件调用关系重建，当签名格式可能不完全匹配时
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.className = $className
          AND m.methodName = $methodName
          AND m.projectPath = $projectPath
        RETURN m.nodeId
        ORDER BY m.startLine
        LIMIT 1
        """)
    String findNodeIdByClassNameAndMethodNameAndProjectPath(
            @Param("className") String className,
            @Param("methodName") String methodName,
            @Param("projectPath") String projectPath);

    /**
     * 按项目路径列表 + 短类名（ENDS WITH） + 方法名精确匹配。
     * 用于 LLM 输出短类名（如 RequireStatusServiceImpl）时的模糊查找。
     */
    @Query("""
        MATCH (m:Method)
        WHERE m.projectPath IN $projectPaths
          AND m.className ENDS WITH $shortClassName AND m.methodName = $methodName
        RETURN m
        """)
    List<MethodNode> findByProjectPathsAndShortClassNameAndMethodName(
        @Param("projectPaths") List<String> projectPaths,
        @Param("shortClassName") String shortClassName,
        @Param("methodName") String methodName
    );

    /**
     * 批量 MERGE 保存方法节点（幂等，遇到重复 nodeId 会更新而非报错）
     */
    @Query("""
        UNWIND $nodes AS n
        MERGE (m:Method {nodeId: n.nodeId})
        SET m.className = n.className,
            m.methodName = n.methodName,
            m.signature = n.signature,
            m.description = n.description,
            m.filePath = n.filePath,
            m.startLine = n.startLine,
            m.endLine = n.endLine,
            m.complexity = n.complexity,
            m.methodBody = n.methodBody,
            m.projectPath = n.projectPath,
            m.serviceName = n.serviceName,
            m.comment = n.comment,
            m.thrownExceptions = n.thrownExceptions,
            m.caughtExceptions = n.caughtExceptions,
            m.language = n.language,
            m.packageName = n.packageName,
            m.codeHash = n.codeHash
        """)
    void mergeAll(@Param("nodes") List<Map<String, Object>> nodes);

    /**
     * 查询项目下所有 Method 的 nodeId + codeHash 投影（用于全量-复用 codeHash 命中判定）。
     * 只取两个字段，避免加载 methodBody 等大字段。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        RETURN m.nodeId AS nodeId, m.codeHash AS codeHash
        """)
    List<CodeHashProjection> findCodeHashByProjectPath(@Param("projectPath") String projectPath);

    /**
     * codeHash 投影 DTO。
     */
    record CodeHashProjection(String nodeId, String codeHash) {}

    /**
     * 批量 MERGE 保存方法节点（全量-复用命中分支）：仅更新结构字段 + codeHash，
     * 不触碰 description / descriptionEmbedding / codeEmbedding，从而复用历史向量。
     */
    @Query("""
        UNWIND $nodes AS n
        MERGE (m:Method {nodeId: n.nodeId})
        SET m.className = n.className,
            m.methodName = n.methodName,
            m.signature = n.signature,
            m.filePath = n.filePath,
            m.startLine = n.startLine,
            m.endLine = n.endLine,
            m.complexity = n.complexity,
            m.methodBody = n.methodBody,
            m.projectPath = n.projectPath,
            m.serviceName = n.serviceName,
            m.comment = n.comment,
            m.thrownExceptions = n.thrownExceptions,
            m.caughtExceptions = n.caughtExceptions,
            m.language = n.language,
            m.packageName = n.packageName,
            m.codeHash = n.codeHash,
            m.archived = false
        """)
    void mergeAllReuseHit(@Param("nodes") List<Map<String, Object>> nodes);

    /**
     * 删除项目下「不在给定 nodeId 集合内」的历史 Method 节点（孤儿清理）。
     * 用于全量-复用构建末尾：源码已删除或逻辑已变更（nodeId 变化）的节点，其向量已失效，当场删除。
     * 决策三 A（2026-12-18）后由 {@link #archiveOrphansByProjectPathAndNotInNodeIds} 替代：归档保留向量。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE NOT m.nodeId IN $nodeIds
        DETACH DELETE m
        """)
    void deleteOrphansByProjectPathAndNotInNodeIds(
        @Param("projectPath") String projectPath,
        @Param("nodeIds") List<String> nodeIds);

    /**
     * 归档孤儿（决策三 A，2026-12-18 用户拍板）：源码已删除/逻辑已变（nodeId 变化）的方法节点
     * 不再删除——删掉业务边、打 archived 标记，**保留节点与向量/描述**。方法回归时
     * {@link #mergeAllReuseHit} 命中会清掉 archived 标记（复活），不用重新生成向量。
     * 读取侧统一过滤 archived（幽灵节点对入口/调用链/语义搜索不可见）。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE NOT m.nodeId IN $nodeIds AND m.archived IS NULL
        WITH m
        OPTIONAL MATCH (m)-[r]-()
        DELETE r
        WITH m
        SET m.archived = true, m.archivedAt = $archivedAt
        RETURN count(m)
        """)
    long archiveOrphansByProjectPathAndNotInNodeIds(
        @Param("projectPath") String projectPath,
        @Param("nodeIds") List<String> nodeIds,
        @Param("archivedAt") long archivedAt);

    /**
     * 归档批处理（决策三 A 真机）：按 filePath 集合归档——源码里已不存在的文件对应的方法节点
     * 删业务边、打 archived 标记，保留节点与向量；读取侧统一过滤。不动其它节点。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE NOT m.filePath IN $files AND m.archived IS NULL
        WITH m
        OPTIONAL MATCH (m)-[r]-()
        DELETE r
        WITH m
        SET m.archived = true, m.archivedAt = $archivedAt
        RETURN count(m)
        """)
    long archiveMethodsMissingFromFiles(
        @Param("projectPath") String projectPath,
        @Param("files") List<String> files,
        @Param("archivedAt") long archivedAt);

    /**
     * 复活（决策三 A 类名口径）：className 命中现存类的 archived 方法清标记。
     * 前缀匹配兼容内部类两种连接符（点号 / $）。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.archived = true
          AND (m.className IN $classes
               OR ANY(c IN $classes WHERE m.className STARTS WITH c + '.')
               OR ANY(c IN $classes WHERE m.className STARTS WITH c + '$'))
        SET m.archived = false, m.archivedAt = null
        RETURN count(m)
        """)
    long reviveMethodsOfClasses(
        @Param("projectPath") String projectPath,
        @Param("classes") List<String> classes);

    /**
     * 归档（决策三 A 类名口径）：className 不命中现存类的未归档方法删业务边 + 打标，
     * 保留节点与向量；读取侧统一过滤。已归档的节点不动。
     */
    @Query("""
        MATCH (m:Method {projectPath: $projectPath})
        WHERE m.archived IS NULL
          AND NOT (m.className IN $classes
               OR ANY(c IN $classes WHERE m.className STARTS WITH c + '.')
               OR ANY(c IN $classes WHERE m.className STARTS WITH c + '$'))
        WITH m
        OPTIONAL MATCH (m)-[r]-()
        DELETE r
        WITH m
        SET m.archived = true, m.archivedAt = $archivedAt
        RETURN count(m)
        """)
    long archiveMethodsMissingFromClasses(
        @Param("projectPath") String projectPath,
        @Param("classes") List<String> classes,
        @Param("archivedAt") long archivedAt);
}
