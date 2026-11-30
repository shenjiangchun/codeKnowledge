# Agent 评测台

> 自动生成于 2026-11-30，基于 `2b5fccc`

| 属性 | 值 |
|------|-----|
| **所属层** | 领域服务层 |
| **目录** | `eval/`（8 个文件） |
| **核心类** | `EvalService`、`EvalRepository`、`EvalScorers`、`KgProbe`、`StableKeys`、`EvalSchemaInitializer` |
| **REST** | `/api/eval/suites`、`/api/eval/runs[/{id}]`、`/api/eval/candidates[/{id}/approve|reject]` |
| **存储** | SQLite `eval_case` / `eval_run` / `eval_case_result` / `eval_candidate` |

---

## 1. 模块概述

### 1.1 职责定义

**核心职责**：回放模式（零算力）的 Agent 输出体检——golden 漂移、流水线自洽、verify 信号，
以及从历史会话挑黄金集候选供人工确认。**不是**质量裁判：指标命名如实，回放只证明有限的事。

| 本模块负责 | 本模块不负责 | 由谁负责 |
|-----------|-------------|---------|
| 回放打分与落库 | 重跑模式（消耗算力） | 暂未实现 |
| 候选黄金集人工确认流转 | 自动登记 golden（approve 只代表放行不代表正确） | — |
| 稳定键（FQCN#method）回查图谱 | nodeId 的稳定保证 | nodeId 含签名 hash，见 [知识图谱构建](./知识图谱构建.md) |

### 1.2 三个确定性打分器

| 指标 | 语义 | 阈值/判定 |
|------|------|----------|
| `golden_resolution_rate` | golden 稳定键在当前图谱的可解析比例 | < 70% → 用例标 `STALE_GOLDEN` 而非记 0 分 |
| `verify_checks_pass_rate` | RAM_IMPACT 会话 verify 检查点六项通过率 | Phase 0 修复 verify 真空后才有信号 |
| `pipeline_self_consistency` | WB_FIX 终态与 tests/e2e 客观结论一致率 | 测试用例与修复出自同一模型，只说明流程自洽 |

### 1.3 候选黄金集

`collectCandidates` 扫历史 `agent_event`：HITL_RES approve 或 CHECKPOINT edited=true 的
impact 输出 → 稳定键 golden + `is_e2e` 标注（项目路径含 test-projects，e2e 自动批准流量
单独剔除）；人工 `approve` 后转成启用用例。

## 2. 依赖关系

| 方向 | 依赖 | 用途 |
|------|------|------|
| 上游 | `ram/repository/AgentEventRepository` | 事件回放（含跨会话 `findByType`） |
| 上游 | `neo4j/repository/Neo4jMethodNodeRepository` | 稳定键回查图谱 |
| 上游 | `workbench/repository/WorkbenchFixRunRepository` | WB_FIX 终态 |

---

> **相关文档**：
> - 架构总览 → [02-架构设计](../02-架构设计/index.md)
> - 会话与事件 → [会话与工作区](./会话与工作区.md)
