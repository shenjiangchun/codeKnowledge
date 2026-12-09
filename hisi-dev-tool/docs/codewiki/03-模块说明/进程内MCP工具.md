# 进程内MCP工具

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

| 属性 | 值 |
|------|-----|
| **所属层** | 接入层 |
| **目录** | `mcp/`（11 个类）+ `config/McpEndpointFilter.java` |
| **规模** | **40 个**只读/分析 `@McpTool` 工具，分布在 6 个工具类（零 `act_*`） |
| **协议** | MCP streamable HTTP（Spring AI MCP Server WebMVC） |
| **端点与双面** | `/mcp`（回环全量面 40 工具）；`/mcp-readonly`（内网只读面 28 工具白名单 + `[McpAudit]` 审计） |
| **服务名** | `hisi-mcp-inproc` |

---

## 1. 模块概述

本模块是**后端进程内的 Spring 原生 MCP 服务端**，按来源 IP（经 `McpSourceClassifier` 与可信反代 `X-Forwarded-For`）分为三态（v6.0 T2.2 / T2.3）：

| 来源判定 | 路由去向 | 暴露能力 | 审计 |
|---------|---------|---------|------|
| 回环来源（`127.0.0.0/8`、`::1`） | 全量面 `/mcp` | 40 个工具（KG 查询、桥接、架构、日志、APM、合并分析；**不含 `act_*`**） | 不记审计 |
| 内网来源（命中 `hisi.mcp.intranet-cidrs`） | 转发到只读面 `/mcp-readonly` | 仅白名单内 28 个只读工具（`kg_*` + `hybrid_search` + `log_query`），硬禁写/执行类工具 | 每条 JSON-RPC 写一行 `[McpAudit] face=readonly` |
| 其余来源 | 403 拒绝 | 无 | 写一行 `[McpAudit] face=rejected`（记录原始 URI） |

> v6.0 T2.3 已整体下线 5 个 `act_*` 动作工具并彻底拆除 `X-Scope-Token` / `HISI_SCOPE_TOKEN` / 令牌请求头管道；RAM 发起/继续/确认分析一律在平台页面操作并经 ADMIN 闸控制。

---

## 2. 双面架构

```mermaid
flowchart LR
    PI["pi 子进程（回环）"]:::ext
    LAN["内网 MCP 客户端 / 编码助手"]:::ext
    PUB["其余公网 / 非授权来源"]:::ext
    FLT["McpEndpointFilter<br/>RoutePaths.of + McpSourceClassifier"]:::proc2
    FULL["/mcp 全量面<br/>40 个工具（无 act_*）"]:::entry
    RO["/mcp-readonly 只读面<br/>28 工具白名单 + McpAudit"]:::core
    REJ["403 Forbidden + McpAudit"]:::ext
    DOM["领域服务层<br/>KnowledgeGraphQueries / 日志 / APM / 合并分析"]:::process

    PI --> FLT
    LAN --> FLT
    PUB --> FLT
    FLT -->|回环| FULL --> DOM
    FLT -->|内网| RO --> DOM
    FLT -->|其余| REJ

    classDef entry fill:#1565c0,stroke:#0d47a1,color:#fff
    classDef core fill:#2e7d32,stroke:#1b5e20,color:#fff
    classDef process fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef proc2 fill:#fff8e1,stroke:#f57c00,color:#e65100
    classDef ext fill:#fce4ec,stroke:#c62828,color:#b71c1c
```

`McpEndpointFilter` 使用 `RoutePaths.of(request)` 解析规范路由路径再匹配端点，彻底防止 `/mcp;x=1`、`/m%63p`、`/mcp-readonly;x=1` 等路径参数与百分号编码绕过判定。

---

## 3. 工具清单（40 个）

| 工具类 | 数量 | 工具 | 内网只读白名单 |
|--------|-----|------|---------------|
| `KgScopeMcpTools` | 1 | `kg_select_scope` | 含 |
| `KgQueryMcpTools` | 10 | `hybrid_search`、`kg_list_projects`、`kg_status`、`kg_method_detail`、`kg_method_by_class`、`kg_root_entries`、`kg_callees_tree`、`kg_entry_points`、`kg_downstream`、`kg_affecting` | 全含（10） |
| `KgBridgeMcpTools` | 6 | `kg_bridges`、`kg_bridge_stats`、`kg_feign_chain`、`kg_mq_chain`、`kg_mybatis_sql`、`kg_implementations` | 全含（6） |
| `KgArchitectureMcpTools` | 8 | `kg_dashboard`、`kg_dsm`、`kg_hotspots`、`kg_domains`、`kg_service_topology`、`kg_blast_radius`、`kg_api_consumers`、`kg_backend_deps` | 全含（8） |
| `LogMcpTools` | 4 | `log_query`、`log_analyze`、`log_report`、`log_report_status`（`reportId` 按 `String` 接参防 JS 18 位雪花 ID 丢精度） | 仅 `log_query`（`log_analyze` 硬禁） |
| `ApmMcpTools` | 6 | `apm_start_session`、`apm_stop_session`、`apm_execute_request`、`apm_list_traces`、`apm_get_trace`、`apm_get_report` | 不含（启动/停止/执行硬禁） |
| `MergeAnalysisMcpTools` | 5 | 合并影响分析索引/详情按需查询工具 | 不含（预留 T2.4 评估） |

> 注：实际注册总数以 `McpToolCatalogTest` 与 `hisi.mcp.read-only-tools`（28 个白名单工具）为准。

---

## 4. 会话与作用域（`McpToolSupport`）

- **项目作用域**：以 MCP `sessionId()` 为键保存会话级项目路径集合（30 分钟 TTL）；`kg_select_scope` 显式设置，其余工具按「显式传参优先、未传取作用域」解析。
- **错误语义**：经 `McpToolSupport.envelope` 将非 200 `ApiResponse` 转为 `isError=true` 的 `CallToolResult`，防止把业务错误当成功吞掉。

---

## 5. 部署配置要点

- `hisi.mcp.intranet-cidrs`（环境变量 `HISI_MCP_INTRANET_CIDRS`）：默认仅私网段；部署至公司内网时**必须配置公司内网 CIDR**，否则内网客户端会被拒 403。
- `hisi.mcp.trust-proxies`（默认 `127.0.0.0/8,::1`）：仅对端命中可信反代时取 `X-Forwarded-For` 最后一个地址；**反向代理必须透传 `X-Forwarded-For`**，否则所有经反代进入的流量都会被视作回环拿到全量面。

---

> **相关文档**：
> - 团队平台与路径翻译 → [团队平台与路径翻译](./团队平台与路径翻译.md)
> - 工具白名单与每流清单 → [pi-agent底座](./pi-agent底座.md)
> - 鉴权与过滤器 → [应用启动与全局配置](./应用启动与全局配置.md)
