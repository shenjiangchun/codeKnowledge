package com.huawei.hisi.knowledgegraph.vector;

import com.huawei.hisi.neo4j.model.ApiClientNode;
import com.huawei.hisi.neo4j.model.ComponentNode;
import com.huawei.hisi.neo4j.model.FrontendRouteNode;
import com.huawei.hisi.neo4j.repository.Neo4jApiClientNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jComponentNodeRepository;
import com.huawei.hisi.neo4j.repository.Neo4jFrontendRouteNodeRepository;
import com.huawei.hisi.neo4j.service.EmbeddingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 前端节点向量化服务。
 *
 * <p>在「构建前后端完整图谱」流程中，为前端节点（Component/FrontendRoute/ApiClient）
 * 生成描述文本并调用 embedding 服务写回 {@code descriptionEmbedding}。单个节点向量
 * 生成失败不阻断其余节点（保留节点、计数失败）。</p>
 *
 * <p>2026-12-17 优化（P1.4）：逐条串行 HTTP 改为批量 embedding（每批
 * {@value #EMBEDDING_BATCH} 个文本一次请求），失败批降级逐条。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FrontendNodeVectorizer {

    private static final int EMBEDDING_BATCH = 50;

    private final EmbeddingService embeddingService;
    private final Neo4jComponentNodeRepository componentNodeRepository;
    private final Neo4jFrontendRouteNodeRepository frontendRouteNodeRepository;
    private final Neo4jApiClientNodeRepository apiClientNodeRepository;

    /**
     * 为某前端项目下所有尚无向量的前端节点生成 embedding 并写回。
     *
     * @param frontendProjectPath 前端项目路径
     * @return 结构化结果（各类节点已向量化数 / 失败数）
     */
    public Map<String, Object> vectorize(String frontendProjectPath) {
        int components = vectorizeComponents(frontendProjectPath);
        int routes = vectorizeRoutes(frontendProjectPath);
        int apiClients = vectorizeApiClients(frontendProjectPath);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("componentEmbeddings", components);
        result.put("routeEmbeddings", routes);
        result.put("apiClientEmbeddings", apiClients);
        result.put("totalEmbeddings", components + routes + apiClients);
        log.info("[FrontendNodeVectorizer] 前端向量化完成: frontend={}, total={}",
                frontendProjectPath, components + routes + apiClients);
        return result;
    }

    private int vectorizeComponents(String projectPath) {
        return vectorizeType("Component",
                () -> componentNodeRepository.findWithoutEmbeddingByProjectPath(projectPath),
                FrontendNodeDescriptionBuilder::forComponent,
                (node, emb) -> componentNodeRepository.updateDescriptionEmbedding(
                        node.getComponentId(), toDoubleList(emb)));
    }

    private int vectorizeRoutes(String projectPath) {
        return vectorizeType("FrontendRoute",
                () -> frontendRouteNodeRepository.findWithoutEmbeddingByProjectPath(projectPath),
                FrontendNodeDescriptionBuilder::forRoute,
                (node, emb) -> frontendRouteNodeRepository.updateDescriptionEmbedding(
                        node.getFrontendRouteId(), toDoubleList(emb)));
    }

    private int vectorizeApiClients(String projectPath) {
        return vectorizeType("ApiClient",
                () -> apiClientNodeRepository.findWithoutEmbeddingByProjectPath(projectPath),
                FrontendNodeDescriptionBuilder::forApiClient,
                (node, emb) -> apiClientNodeRepository.updateDescriptionEmbedding(
                        node.getApiClientId(), toDoubleList(emb)));
    }

    /**
     * 通用批量向量化：查询待处理节点 → 按 {@link #EMBEDDING_BATCH} 分批批量 embedding → 写回。
     * 批次失败时降级为逐条（保持原有"单节点失败不阻断其余"语义）。
     */
    private <T> int vectorizeType(String type, Supplier<List<T>> finder,
                                  Function<T, String> textBuilder,
                                  BiConsumer<T, float[]> writer) {
        List<T> nodes = finder.get();
        if (nodes.isEmpty()) {
            return 0;
        }
        int ok = 0;
        int fail = 0;
        for (int offset = 0; offset < nodes.size(); offset += EMBEDDING_BATCH) {
            int end = Math.min(offset + EMBEDDING_BATCH, nodes.size());
            List<T> batch = nodes.subList(offset, end);
            List<String> texts = batch.stream().map(textBuilder).toList();
            try {
                List<float[]> embeddings = embeddingService.batchGenerateEmbeddings(texts);
                if (embeddings == null || embeddings.size() != batch.size()) {
                    // 批量响应条数不匹配 → 整批降级逐条（不逐条误判为写失败）
                    throw new IllegalStateException("批量向量数量不匹配: expected=" + batch.size()
                            + ", actual=" + (embeddings == null ? 0 : embeddings.size()));
                }
                for (int i = 0; i < batch.size(); i++) {
                    try {
                        writer.accept(batch.get(i), embeddings.get(i));
                        ok++;
                    } catch (Exception e) {
                        fail++;
                        log.warn("[FrontendNodeVectorizer] {} 向量写回失败: {}", type, e.getMessage());
                    }
                }
            } catch (Exception e) {
                log.warn("[FrontendNodeVectorizer] {} 批量向量失败: {}, 降级逐条", type, e.getMessage());
                for (T node : batch) {
                    try {
                        float[] emb = embeddingService.generateEmbedding(textBuilder.apply(node));
                        writer.accept(node, emb);
                        ok++;
                    } catch (Exception ex) {
                        fail++;
                        log.warn("[FrontendNodeVectorizer] {} 向量失败", type, ex);
                    }
                }
            }
        }
        logFail(type, ok, fail);
        return ok;
    }

    private void logFail(String type, int ok, int fail) {
        if (fail > 0) {
            log.warn("[FrontendNodeVectorizer] {} 向量化: 成功={}, 失败={}", type, ok, fail);
        }
    }

    private static List<Double> toDoubleList(float[] arr) {
        if (arr == null) {
            return List.of();
        }
        List<Double> list = new ArrayList<>(arr.length);
        for (float f : arr) {
            list.add((double) f);
        }
        return list;
    }
}
