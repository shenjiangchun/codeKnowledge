package com.huawei.hisi.neo4j.config;

import com.huawei.hisi.config.EmbeddingModelConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Neo4j 初始化器
 * 在应用启动时自动创建约束和索引
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "neo4j.uri")
public class Neo4jInitializer {

    private final Driver neo4jDriver;
    private final SessionConfig neo4jSessionConfig;
    private final EmbeddingModelConfig embeddingModelConfig;

    /**
     * 唯一性约束列表
     * 注意：属性名必须与实体类 @Property 注解一致
     */
    private static final List<String> UNIQUE_CONSTRAINTS = List.of(
        "CREATE CONSTRAINT method_nodeId_unique IF NOT EXISTS FOR (m:Method) REQUIRE m.nodeId IS UNIQUE",
        "CREATE CONSTRAINT entryPoint_entryId_unique IF NOT EXISTS FOR (e:EntryPoint) REQUIRE e.entryId IS UNIQUE",
        "CREATE CONSTRAINT service_serviceId_unique IF NOT EXISTS FOR (s:Service) REQUIRE s.serviceId IS UNIQUE",
        "CREATE CONSTRAINT log_chunk_nodeId_unique IF NOT EXISTS FOR (l:LogChunk) REQUIRE l.nodeId IS UNIQUE",
        "CREATE CONSTRAINT sql_nodeId_unique IF NOT EXISTS FOR (s:Sql) REQUIRE s.nodeId IS UNIQUE",
        "CREATE CONSTRAINT moduleNode_moduleId_unique IF NOT EXISTS FOR (m:ModuleNode) REQUIRE m.moduleId IS UNIQUE",
        "CREATE CONSTRAINT domainNode_domainId_unique IF NOT EXISTS FOR (d:DomainNode) REQUIRE d.domainId IS UNIQUE",
        "CREATE CONSTRAINT churnNode_nodeId_unique IF NOT EXISTS FOR (c:ChurnNode) REQUIRE c.nodeId IS UNIQUE",
        "CREATE CONSTRAINT classNode_classId_unique IF NOT EXISTS FOR (c:Class) REQUIRE c.classId IS UNIQUE",
        "CREATE CONSTRAINT component_componentId_unique IF NOT EXISTS FOR (c:Component) REQUIRE c.componentId IS UNIQUE",
        "CREATE CONSTRAINT apiClient_apiClientId_unique IF NOT EXISTS FOR (a:ApiClient) REQUIRE a.apiClientId IS UNIQUE",
        "CREATE CONSTRAINT frontendRoute_frontendRouteId_unique IF NOT EXISTS FOR (r:FrontendRoute) REQUIRE r.frontendRouteId IS UNIQUE",
        "CREATE CONSTRAINT aggCheckpoint_checkpointId_unique IF NOT EXISTS FOR (a:AggregationCheckpoint) REQUIRE a.checkpointId IS UNIQUE",
        // 2026-12-30 REL-8：迁移版本记录节点（见 initialize 里的 BACKFILL 按版本守卫）
        "CREATE CONSTRAINT schemaMigration_id_unique IF NOT EXISTS FOR (m:SchemaMigration) REQUIRE m.id IS UNIQUE"
    );

    /**
     * 存在性约束列表
     */
    private static final List<String> EXISTS_CONSTRAINTS = List.of(
        "CREATE CONSTRAINT method_className_exists IF NOT EXISTS FOR (m:Method) REQUIRE m.className IS NOT NULL",
        "CREATE CONSTRAINT method_methodName_exists IF NOT EXISTS FOR (m:Method) REQUIRE m.methodName IS NOT NULL",
        "CREATE CONSTRAINT entryPoint_entryKey_exists IF NOT EXISTS FOR (e:EntryPoint) REQUIRE e.entryKey IS NOT NULL"
    );

    /**
     * 全文索引列表
     */
    private static final List<String> FULLTEXT_INDEXES = List.of(
        "CREATE FULLTEXT INDEX method_fulltext_index IF NOT EXISTS FOR (m:Method) ON EACH [m.className, m.methodName, m.signature, m.description]",
        "CREATE FULLTEXT INDEX entry_point_fulltext_index IF NOT EXISTS FOR (e:EntryPoint) ON EACH [e.entryKey, e.entryType]"
    );

    /**
     * 范围索引列表
     * 用于按项目路径查询、入口键查询等高频操作
     */
    private static final List<String> RANGE_INDEXES = List.of(
        // Method 节点索引
        "CREATE INDEX method_projectPath_index IF NOT EXISTS FOR (m:Method) ON (m.projectPath)",
        "CREATE INDEX method_className_index IF NOT EXISTS FOR (m:Method) ON (m.className)",
        "CREATE INDEX method_methodName_index IF NOT EXISTS FOR (m:Method) ON (m.methodName)",
        "CREATE INDEX method_serviceName_index IF NOT EXISTS FOR (m:Method) ON (m.serviceName)",
        "CREATE INDEX method_startLine_index IF NOT EXISTS FOR (m:Method) ON (m.startLine)",
        "CREATE INDEX method_complexity_index IF NOT EXISTS FOR (m:Method) ON (m.complexity)",
        "CREATE INDEX method_codeHash_index IF NOT EXISTS FOR (m:Method) ON (m.codeHash)",
        "CREATE INDEX method_packageName_index IF NOT EXISTS FOR (m:Method) ON (m.packageName)",
        // EntryPoint 节点索引
        "CREATE INDEX entryPoint_projectPath_index IF NOT EXISTS FOR (e:EntryPoint) ON (e.projectPath)",
        "CREATE INDEX entryPoint_entryKey_index IF NOT EXISTS FOR (e:EntryPoint) ON (e.entryKey)",
        "CREATE INDEX entryPoint_entryType_index IF NOT EXISTS FOR (e:EntryPoint) ON (e.entryType)",
        "CREATE INDEX entryPoint_methodNodeId_index IF NOT EXISTS FOR (e:EntryPoint) ON (e.methodNodeId)",
        "CREATE INDEX entryPoint_serviceName_index IF NOT EXISTS FOR (e:EntryPoint) ON (e.serviceName)",
        // codegraph sidecar 新增关系索引（CONTAINS / IMPORTS / REFERENCES）
        "CREATE INDEX contains_projectPath_index IF NOT EXISTS FOR ()-[r:CONTAINS]-() ON (r.projectPath)",
        "CREATE INDEX imports_projectPath_index IF NOT EXISTS FOR ()-[r:IMPORTS]-() ON (r.projectPath)",
        "CREATE INDEX references_projectPath_index IF NOT EXISTS FOR ()-[r:REFERENCES]-() ON (r.projectPath)",
        // ModuleNode 索引
        "CREATE INDEX moduleNode_moduleId_index IF NOT EXISTS FOR (m:ModuleNode) ON (m.moduleId)",
        "CREATE INDEX moduleNode_moduleName_index IF NOT EXISTS FOR (m:ModuleNode) ON (m.moduleName)",
        "CREATE INDEX moduleNode_level_index IF NOT EXISTS FOR (m:ModuleNode) ON (m.level)",
        "CREATE INDEX moduleNode_projectPath_index IF NOT EXISTS FOR (m:ModuleNode) ON (m.projectPath)",
        // ChurnNode 索引
        "CREATE INDEX churnNode_filePath_index IF NOT EXISTS FOR (c:ChurnNode) ON (c.filePath)",
        "CREATE INDEX churnNode_projectPath_index IF NOT EXISTS FOR (c:ChurnNode) ON (c.projectPath)",
        // DomainNode 索引
        "CREATE INDEX domainNode_domainId_index IF NOT EXISTS FOR (d:DomainNode) ON (d.domainId)",
        "CREATE INDEX domainNode_projectPath_index IF NOT EXISTS FOR (d:DomainNode) ON (d.projectPath)",
        // ClassNode 索引
        "CREATE INDEX classNode_classId_index IF NOT EXISTS FOR (c:Class) ON (c.classId)",
        "CREATE INDEX classNode_projectPath_index IF NOT EXISTS FOR (c:Class) ON (c.projectPath)",
        // ComponentNode 索引
        "CREATE INDEX component_projectPath_index IF NOT EXISTS FOR (c:Component) ON (c.projectPath)",
        // ApiClientNode 索引
        "CREATE INDEX apiClient_projectPath_index IF NOT EXISTS FOR (a:ApiClient) ON (a.projectPath)",
        "CREATE INDEX apiClient_url_index IF NOT EXISTS FOR (a:ApiClient) ON (a.url)",
        // FrontendRouteNode 索引
        "CREATE INDEX frontendRoute_projectPath_index IF NOT EXISTS FOR (r:FrontendRoute) ON (r.projectPath)",
        // AggregationCheckpoint 索引
        "CREATE INDEX aggCheckpoint_checkpointId_index IF NOT EXISTS FOR (a:AggregationCheckpoint) ON (a.checkpointId)",
        "CREATE INDEX aggCheckpoint_projectPath_index IF NOT EXISTS FOR (a:AggregationCheckpoint) ON (a.projectPath)"
    );

    /**
     * 向量索引定义（不含维度，维度统一取自运行时 {@link EmbeddingModelConfig#getDimension()}）。
     * 仅列出由本后端创建、维度应跟随 embedding 模型的索引；codegraph sidecar 建的
     * {@code interface_vector_index}(384) 等不在其内，自愈逻辑不触碰。
     */
    private record VectorIndexSpec(String name, String label, String property) {
        String createCypher(int dimension) {
            return "CREATE VECTOR INDEX " + name + " IF NOT EXISTS FOR (n:" + label + ") ON n." + property
                    + " OPTIONS {indexConfig: {`vector.dimensions`: " + dimension
                    + ", `vector.similarity_function`: 'cosine'}}";
        }
    }

    private static final List<VectorIndexSpec> VECTOR_INDEX_SPECS = List.of(
        // Method 向量索引（双向量：description + code）
        new VectorIndexSpec("method_description_vector_index", "Method", "descriptionEmbedding"),
        new VectorIndexSpec("method_code_vector_index", "Method", "codeEmbedding"),
        // SQL 向量索引
        new VectorIndexSpec("sql_node_vector_index", "Sql", "sqlEmbedding"),
        // ClassNode 向量索引（类级语义检索）
        new VectorIndexSpec("classNode_description_vector_index", "Class", "descriptionEmbedding"),
        // EntryPoint 向量索引（双向量：brief + detailed）
        new VectorIndexSpec("entry_point_brief_vector_index", "EntryPoint", "briefEmbedding"),
        new VectorIndexSpec("entry_point_detailed_vector_index", "EntryPoint", "detailedEmbedding"),
        // LogChunk 向量索引（日志相似度检索）
        new VectorIndexSpec("logEmbedding", "LogChunk", "embedding"),
        // 前端节点向量索引（语义检索命中前端节点）
        new VectorIndexSpec("component_description_vector_index", "Component", "descriptionEmbedding"),
        new VectorIndexSpec("frontendRoute_description_vector_index", "FrontendRoute", "descriptionEmbedding"),
        new VectorIndexSpec("apiClient_description_vector_index", "ApiClient", "descriptionEmbedding")
    );

    /**
     * 待删除索引列表
     * 用于清理已废弃的索引（如旧版的 method_vector_index，
     * 对应 MethodNode.embedding 字段已移除）。
     */
    private static final List<String> DROP_INDEXES = List.of(
        "DROP INDEX method_vector_index IF EXISTS",
        "DROP INDEX method_pub_path IF EXISTS",
        "DROP INDEX entrypoint_pub_path IF EXISTS",
        "DROP INDEX sql_pub_path IF EXISTS",
        "DROP INDEX service_pub_path IF EXISTS",
        // 已废弃的旧 SQL 向量索引（与 sql_node_vector_index 同 label+property）。必须保留这条 DROP：
        // 它还在的时候，上面 reconcileVectorIndexes 建 sql_node_vector_index 会被 Neo4j 的等价索引限制
        // 静默忽略——老的库靠这条语句才能迁移过来；新库上是幂等的空操作。
        "DROP INDEX sql_vector_index IF EXISTS",
        "DROP CONSTRAINT service_name_unique IF EXISTS"
    );

    /**
     * 一次性数据回填语句列表
     * 用于将历史数据迁移到新字段；语句本身必须是幂等的（通过 WHERE 条件排除已处理数据）
     */
    static final List<String> BACKFILL_STATEMENTS = List.of(
        // Remove publicProjectPath property from all nodes (cleanup migration)
        "MATCH (n) WHERE n.publicProjectPath IS NOT NULL REMOVE n.publicProjectPath",
        // 旧分层枚举脏标签归一（现行枚举：CONTROLLER/SERVICE/REPOSITORY/MODEL/UTILITY/UNKNOWN）
        "MATCH (mod:ModuleNode) WHERE mod.layerRole = 'DATA' SET mod.layerRole = 'MODEL'",
        "MATCH (mod:ModuleNode) WHERE mod.layerRole = 'MAPPER' SET mod.layerRole = 'REPOSITORY'"
    );

    /** 与 {@link #BACKFILL_STATEMENTS} 一一对应的迁移版本 id（写入 :SchemaMigration 节点）。 */
    static final List<String> BACKFILL_MIGRATION_IDS = List.of(
        "neo4j-backfill-remove-publicProjectPath",
        "neo4j-backfill-module-layerRole-DATA-to-MODEL",
        "neo4j-backfill-module-layerRole-MAPPER-to-REPOSITORY"
    );

    /** REL-8：该迁移是否已执行并记录（:SchemaMigration 节点存在）。 */
    private static boolean isMigrationRecorded(Session session, String migrationId) {
        return session.run(
                "MATCH (m:SchemaMigration {id: $id}) RETURN count(m) AS cnt",
                Map.of("id", migrationId)).single().get("cnt").asLong() > 0;
    }

    /** REL-8：记录迁移已执行。 */
    private static void recordMigration(Session session, String migrationId) {
        session.run(
                "MERGE (m:SchemaMigration {id: $id}) SET m.appliedAt = datetime()",
                Map.of("id", migrationId)).consume();
    }

    /**
     * 应用启动完成后执行初始化
     */
    @EventListener(ApplicationReadyEvent.class)
    public void initialize() {
        log.info("开始初始化 Neo4j 约束和索引...");

        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            int successCount = 0;
            int failCount = 0;

            // 创建唯一性约束
            log.info("创建唯一性约束...");
            for (String cypher : UNIQUE_CONSTRAINTS) {
                try {
                    session.run(cypher).consume();
                    successCount++;
                    log.debug("成功创建约束: {}", extractConstraintName(cypher));
                } catch (Exception e) {
                    log.warn("创建约束失败: {} - {}", extractConstraintName(cypher), e.getMessage());
                    failCount++;
                }
            }

            // 创建存在性约束
            log.info("创建存在性约束...");
            for (String cypher : EXISTS_CONSTRAINTS) {
                try {
                    session.run(cypher).consume();
                    successCount++;
                    log.debug("成功创建约束: {}", extractConstraintName(cypher));
                } catch (Exception e) {
                    log.warn("创建约束失败: {} - {}", extractConstraintName(cypher), e.getMessage());
                    failCount++;
                }
            }

            // 创建全文索引
            log.info("创建全文索引...");
            for (String cypher : FULLTEXT_INDEXES) {
                try {
                    session.run(cypher).consume();
                    successCount++;
                    log.debug("成功创建全文索引: {}", extractIndexName(cypher));
                } catch (Exception e) {
                    log.warn("创建全文索引失败: {} - {}", extractIndexName(cypher), e.getMessage());
                    failCount++;
                }
            }

            // 创建范围索引
            log.info("创建范围索引...");
            for (String cypher : RANGE_INDEXES) {
                try {
                    session.run(cypher).consume();
                    successCount++;
                    log.debug("成功创建范围索引: {}", extractIndexName(cypher));
                } catch (Exception e) {
                    log.warn("创建范围索引失败: {} - {}", extractIndexName(cypher), e.getMessage());
                    failCount++;
                }
            }

            // 创建向量索引（维度跟随运行时 embedding 模型；已存在且维度不符则先删后建）
            log.info("创建向量索引...");
            reconcileVectorIndexes(session);

            // 删除已废弃的索引
            log.info("删除已废弃的索引...");
            for (String cypher : DROP_INDEXES) {
                try {
                    session.run(cypher).consume();
                    successCount++;
                    log.debug("成功删除索引: {}", cypher);
                } catch (Exception e) {
                    log.warn("删除索引失败: {} - {}", cypher, e.getMessage());
                    failCount++;
                }
            }

            // 执行一次性数据回填（REL-8：按 SchemaMigration 版本记录守卫——首次启动执行一次并记录，
            // 之后每次启动跳过，不再每启全图 MATCH(n) 回填；执行失败则不记录，下次启动重试）
            log.info("执行数据回填语句（按迁移版本守卫）...");
            for (int i = 0; i < BACKFILL_STATEMENTS.size(); i++) {
                String cypher = BACKFILL_STATEMENTS.get(i);
                String migrationId = i < BACKFILL_MIGRATION_IDS.size() ? BACKFILL_MIGRATION_IDS.get(i) : "backfill-" + i;
                try {
                    if (isMigrationRecorded(session, migrationId)) {
                        log.debug("回填迁移 {} 已执行过，跳过", migrationId);
                        continue;
                    }
                    session.run(cypher).consume();
                    recordMigration(session, migrationId);
                    successCount++;
                    log.debug("成功执行回填语句: {}", migrationId);
                } catch (Exception e) {
                    log.warn("执行回填语句失败: {} - {}", migrationId, e.getMessage());
                    failCount++;
                }
            }

            log.info("Neo4j 初始化完成: 成功={}, 失败={}", successCount, failCount);

            // 验证初始化结果
            verifyInitialization(session);

        } catch (Exception e) {
            log.error("Neo4j 初始化失败: {}", e.getMessage(), e);
        }
    }

    /**
     * 向量索引维度自愈：期望维度取自运行时 {@link EmbeddingModelConfig#getDimension()}（与
     * 向量生成同源）。对每个受管向量索引：
     * <ul>
     *   <li>不存在 → 按期望维度创建</li>
     *   <li>已存在且维度不符 → 仅告警并保留现状（不做破坏性 {@code DROP}，交由人工核对）</li>
     *   <li>已存在且维度一致 → 跳过</li>
     * </ul>
     * 幂等；不在 {@link #VECTOR_INDEX_SPECS} 清单内的向量索引（如 sidecar 的 384 维
     * interface_vector_index）不触碰。
     */
    private void reconcileVectorIndexes(Session session) {
        int expectedDimension = embeddingModelConfig.getDimension();
        Map<String, Integer> actualDimensions = readVectorIndexDimensions(session);

        for (VectorIndexSpec spec : VECTOR_INDEX_SPECS) {
            try {
                Integer actual = actualDimensions.get(spec.name());
                if (actual == null) {
                    session.run(spec.createCypher(expectedDimension)).consume();
                    // CREATE … IF NOT EXISTS 不报错不等于建成了：同 label+property 已有另一个向量索引时
                    // （Neo4j 的等价索引限制），这条语句是静默空操作。所以回查一次，按实际情况记日志，
                    // 不能无条件打印「已创建」——那会在索引根本不存在时让人以为一切正常。
                    if (readVectorIndexDimensions(session).containsKey(spec.name())) {
                        log.info("[Neo4jInitializer] 向量索引已创建: {} (dim={})", spec.name(), expectedDimension);
                    } else {
                        log.warn("[Neo4jInitializer] 向量索引未创建成功（CREATE 未报错但索引不存在，通常是同 label+property "
                                + "已有另一个向量索引）: {} (label={}, property={})，请人工核对",
                                spec.name(), spec.label(), spec.property());
                    }
                } else if (actual != expectedDimension) {
                    // 维度不一致：不做破坏性 DROP 重建，仅告警保留现状，交由人工核对（防御性加固）
                    log.warn("[Neo4jInitializer] 向量索引维度不一致，保留现状未重建: {} ({} -> {})，请人工核对",
                            spec.name(), actual, expectedDimension);
                }
            } catch (Exception e) {
                log.warn("[Neo4jInitializer] 向量索引自愈失败: {} - {}", spec.name(), e.getMessage());
            }
        }
    }

    /**
     * 读取当前库中所有向量索引的实际维度，返回 {@code 索引名 -> 维度}。
     */
    private Map<String, Integer> readVectorIndexDimensions(Session session) {
        Map<String, Integer> dims = new HashMap<>();
        try {
            var result = session.run("SHOW VECTOR INDEXES YIELD name, options RETURN name, options");
            while (result.hasNext()) {
                var record = result.next();
                String name = record.get("name").asString();
                var options = record.get("options");
                if (options != null && !options.isNull()) {
                    var indexConfig = options.get("indexConfig");
                    if (indexConfig != null && !indexConfig.isNull()) {
                        var dim = indexConfig.get("vector.dimensions");
                        if (dim != null && !dim.isNull()) {
                            dims.put(name, dim.asInt());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[Neo4jInitializer] 读取向量索引维度失败: {}", e.getMessage());
        }
        return dims;
    }

    /**
     * 验证初始化结果
     */
    private void verifyInitialization(Session session) {
        try {
            // 统计约束数量
            var constraintCount = session.run("SHOW CONSTRAINTS YIELD name RETURN count(*) AS count").single();
            log.info("约束数量: {}", constraintCount.get("count").asLong());

            // 统计索引数量
            var indexCount = session.run("SHOW INDEXES YIELD name RETURN count(*) AS count").single();
            log.info("索引数量: {}", indexCount.get("count").asLong());

        } catch (Exception e) {
            log.warn("验证初始化结果失败: {}", e.getMessage());
        }
    }

    /**
     * 从 Cypher 语句中提取约束名称
     */
    private String extractConstraintName(String cypher) {
        try {
            int start = cypher.indexOf("CONSTRAINT ") + 11;
            int end = cypher.indexOf(" IF NOT EXISTS");
            if (end == -1) {
                end = cypher.indexOf(" FOR");
            }
            return cypher.substring(start, end).trim();
        } catch (Exception e) {
            return "unknown";
        }
    }

    /**
     * 从 Cypher 语句中提取索引名称
     */
    private String extractIndexName(String cypher) {
        try {
            int start = cypher.indexOf("INDEX ") + 6;
            int end = cypher.indexOf(" IF NOT EXISTS");
            if (end == -1) {
                end = cypher.indexOf(" FOR");
            }
            return cypher.substring(start, end).trim();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
