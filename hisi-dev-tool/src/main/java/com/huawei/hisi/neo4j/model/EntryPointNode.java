package com.huawei.hisi.neo4j.model;

import lombok.Data;
import lombok.Builder;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import org.springframework.data.annotation.Transient;
import org.springframework.data.neo4j.core.schema.Id;
import org.springframework.data.neo4j.core.schema.Node;
import org.springframework.data.neo4j.core.schema.Property;

import java.util.List;

/**
 * 入口点节点实体 (Neo4j)
 * 表示代码的入口点，如HTTP接口、定时任务、消息消费者等
 *
 * 注意：入口点与方法的关系通过 methodNodeId 字段关联，
 * 而非 Neo4j 关系，以避免框架自动加载不存在的关系。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Node("EntryPoint")
public class EntryPointNode {

    /**
     * 入口点唯一标识
     */
    @Id
    @Property("entryId")
    private String entryId;

    /**
     * 入口类型: HTTP/SCHEDULED/MQ_CONSUMER/GRPC/RMI
     */
    @Property("entryType")
    private String entryType;

    /**
     * 入口标识 (URI/cron表达式/队列名等)
     */
    @Property("entryKey")
    private String entryKey;

    /**
     * 入口详细信息 (JSON格式)
     */
    @Property("entryInfo")
    private String entryInfo;

    /**
     * 所属项目路径
     */
    @Property("projectPath")
    private String projectPath;

    /**
     * 编程语言: java/python/...
     */
    @Property("language")
    private String language;

    /**
     * 框架: spring/fastapi/django/...
     */
    @Property("framework")
    private String framework;

    /**
     * 所属服务名
     */
    @Property("serviceName")
    private String serviceName;

    /**
     * 关联的方法节点ID
     * 通过字段存储而非Neo4j关系，避免框架自动加载
     */
    @Property("methodNodeId")
    private String methodNodeId;

    /**
     * 简要描述（30字以内，一句话概括入口核心功能）
     */
    @Property("briefDescription")
    private String briefDescription;

    /**
     * 详细描述（100-200字，包含业务场景、处理流程、数据流转）
     */
    @Property("detailedDescription")
    private String detailedDescription;

    /**
     * 简要描述向量（用于语义检索）
     *
     * <p>2026-12-30 性能采样治理：标 @Transient，不参与 SDN 实体读写。两个 4096 维向量在
     * {@code List<Double>} 下每个入口点要装箱 8192 个 Double，而所有实体查询/调用方都不读它
     * （向量的写入走 Cypher {@code updateDescriptionAndEmbedding}，检索走向量索引/Cypher）。</p>
     */
    @Transient
    private List<Double> briefEmbedding;

    /**
     * 详细描述向量（用于语义检索）——同上，@Transient 避免实体加载时整列装箱。
     */
    @Transient
    private List<Double> detailedEmbedding;

    /**
     * 入口类型常量
     */
    /**
     * HTTP 动词（HTTP/FEIGN_CLIENT 入口；由映射注解析出，@RequestMapping 读 method 属性）
     */
    @Property("httpMethod")
    private String httpMethod;

    /**
     * 路径模板（变量段归一成 {}，已拼上 context-path；保留大小写）
     */
    @Property("path")
    private String path;

    /**
     * 所属微服务名（spring.application.name；解析不到时为目录名）
     */
    @Property("microService")
    private String microService;

    /**
     * RPC 契约的接口全限定名（Feign 接口 / Dubbo interfaceClass / gRPC 外部类）
     */
    @Property("interfaceName")
    private String interfaceName;

    /**
     * 跨服务精确匹配键：接口全限定名.方法名(参数类型全限定名,…) [|version|group]
     */
    @Property("rpcSignature")
    private String rpcSignature;

    /**
     * RPC 的 version / group（Dubbo），其余为空
     */
    @Property("rpcVersion")
    private String rpcVersion;

    @Property("rpcGroup")
    private String rpcGroup;

    /**
     * MQ 消费者的 topic（RabbitMQ 为 exchange|queue）；从 entryKey 拆出，跨服务按 topic 精确匹配
     */
    @Property("topic")
    private String topic;

    /**
     * 这个 HTTP 映射是否声明在接口上（共享 API 的写法：接口方法带 @GetMapping，由提供方的 Controller 实现）。
     * 接口上的映射只是契约，不是对外端点：接口所在的模块（user-api 之类的纯 API 包）不提供 HTTP 服务，
     * 跨服务匹配时不当成提供方。null = 旧数据，未知。
     */
    @Property("interfaceDeclared")
    private Boolean interfaceDeclared;

    public static final String TYPE_HTTP = "HTTP";
    public static final String TYPE_SCHEDULED = "SCHEDULED";
    public static final String TYPE_MQ_CONSUMER = "MQ_CONSUMER";
    public static final String TYPE_GRPC = "GRPC";
    public static final String TYPE_RMI = "RMI";
    public static final String TYPE_FASTAPI_ROUTE = "FASTAPI_ROUTE";
    public static final String TYPE_FLASK_ROUTE = "FLASK_ROUTE";
    public static final String TYPE_DJANGO_VIEW = "DJANGO_VIEW";
    public static final String TYPE_CELERY_TASK = "CELERY_TASK";
    public static final String TYPE_FEIGN_CLIENT = "FEIGN_CLIENT";
    public static final String TYPE_MAIN = "MAIN";
}