package com.huawei.hisi.knowledgegraph.service;

import lombok.extern.slf4j.Slf4j;
import org.neo4j.driver.Driver;
import org.neo4j.driver.Session;
import org.neo4j.driver.SessionConfig;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * Class -[:HAS_METHOD]-> Method 边的存量回填。
 *
 * <p>该边曾只在聚合 Stage5（{@code MultiDimensionCommunityDetector}）里为「划入领域的类」创建——
 * 领域检测失败或没覆盖到的项目，架构诊断的类级/模块级查询（上帝类、枢纽类、循环依赖下钻）全部为空。
 * 现在建图时全量挂接（{@link KnowledgeGraphBuilder}），本 runner 启动时把存量图谱一次补齐：
 * 以后每次建图都会重挂，幂等（MERGE），无需再手工跑 Cypher。
 *
 * <p>后台线程执行：图谱可能很大，不阻塞启动；Neo4j 未就绪时只记日志，由下次启动或下次建图补上。
 */
@Slf4j
@Component
public class ClassHasMethodBackfill {

    private final Driver neo4jDriver;
    private final SessionConfig neo4jSessionConfig;

    public ClassHasMethodBackfill(Driver neo4jDriver, SessionConfig neo4jSessionConfig) {
        this.neo4jDriver = neo4jDriver;
        this.neo4jSessionConfig = neo4jSessionConfig;
    }

    @PostConstruct
    void init() {
        Thread worker = new Thread(this::backfill, "class-has-method-backfill");
        worker.setDaemon(true);
        worker.start();
    }

    void backfill() {
        try (Session session = neo4jDriver.session(neo4jSessionConfig)) {
            long start = System.currentTimeMillis();
            var summary = session.run("""
                    MATCH (c:Class)
                    MATCH (m:Method {projectPath: c.projectPath, className: c.className})
                    MERGE (c)-[:HAS_METHOD]->(m)
                    """).consume();
            log.info("[KG] Class-[:HAS_METHOD]->Method 存量回填完成: 新建 {} 条边 ({}ms)",
                    summary.counters().relationshipsCreated(), System.currentTimeMillis() - start);
        } catch (Exception e) {
            log.warn("[KG] Class-[:HAS_METHOD]->Method 存量回填失败（Neo4j 未就绪时由下次启动或建图补）: {}", e.getMessage());
        }
    }
}
