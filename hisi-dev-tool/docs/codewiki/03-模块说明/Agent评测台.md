# Agent 评测台

> 自动生成于 2026-12-09，基于 `5174365` 版本（v6.0）

| 属性 | 值 |
|------|-----|
| **所属层** | 应用层 + 领域服务层 |
| **目录** | `eval/`（9 个文件） |
| **核心类** | `EvalController`、`EvalService`、`EvalRepository`、`EvalScorers`、`KgProbe`、`StableKeys`、`EvalSchemaInitializer` |
| **REST** | `/api/eval/suites`、`/api/eval/runs`、`/api/eval/runs/{id}`、`/api/eval/runs/{suite}`、`/api/eval/candidates`、`/api/eval/candidates/refresh`、`/api/eval/candidates/{id}/approve`、`/api/eval/candidates/{id}/reject` |
| **存储** | SQLite `eval_case` / `eval_run` / `eval_case_result` / `eval_candidate` |

---

## 1. 模块概述

**核心职责**：零算力回放模式的 Agent 输出体检——检测黄金集漂移、流水线自洽、verify 校验信号，以及从历史 `agent_event` 挑选黄金集候选供人工审批。

```mermaid
flowchart LR
    EVT[("SQLite<br/>agent_event / workbench_fix_run")]:::data
    COL["EvalService.collectCandidates<br/>提取 HITL / 编辑后检查点"]:::proc
    CAND["eval_candidate<br/>人工 approve / reject"]:::core
    CASE["eval_case<br/>启用黄金集"]:::data
    SC["EvalScorers + KgProbe<br/>3 项确定性回放打分"]:::proc
    NEO[("Neo4j<br/>稳定键回查")]:::data
    RUN[("eval_run / eval_case_result")]:::data

    EVT --> COL --> CAND -->|approve| CASE --> SC --> RUN
    SC --> NEO

    classDef proc fill:#e3f2fd,stroke:#1976d2,color:#0d47a1
    classDef core fill:#fff8e1,stroke:#f57c00,color:#e65100
    classDef data fill:#e8f5e9,stroke:#388e3c,color:#1b5e20
```

### 三个确定性打分器

| 指标 | 语义 | 阈值 / 判定 |
|------|------|------------|
| `golden_resolution_rate` | golden 稳定键（`FQCN#method`）在当前 Neo4j 图谱的可解析比例 | `< 70%` 标记 `STALE_GOLDEN` |
| `verify_checks_pass_rate` | `RAM_IMPACT` 会话 verify 检查点六项通过率 | 检验确认门前验证有效性 |
| `pipeline_self_consistency` | `WB_FIX` 终态与 tests / e2e 客观结论一致率 | 检验自动修复流程自洽性 |

---

## 2. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | `ram/repository/AgentEventRepository` | 跨会话事件回放 |
| 上游 | `neo4j/repository/Neo4jMethodNodeRepository` | 稳定键回查图谱 |
| 上游 | `workbench/repository/WorkbenchFixRunRepository` | 读取修复运行终态 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - 会话与事件表 → [数据模型](../06-数据模型/index.md)
> - 工作台自动修复 → [工作台与自动修复](./工作台与自动修复.md)
