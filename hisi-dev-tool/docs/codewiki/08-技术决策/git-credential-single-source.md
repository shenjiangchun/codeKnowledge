# ADR：Git 凭据与仓库路径的单一事实源

| 属性 | 值 |
|------|-----|
| **状态** | Accepted |
| **日期** | 2026-11-30 |
| **涉及模块** | 远端项目管理（remote_project）、Git 操作接口（/api/git/*） |

## 背景

历史上存在两套配置源与两类静默失败：

1. **路径解析割裂**：克隆时 `full_path` 已固化进 `remote_project` 表，但拉取仍按 `app.project_dir`（application.yml 静态值）动态推导；配置失效/迁移后推导出的目录不存在，`Git.open` 抛异常。
2. **凭据兜底**：`GitController#getCredentialsProvider` 找不到库内凭据时回落全局 `codeHubUser/codeHubPassword`（默认 `placeholder`），把「未登记凭据」变成不可审计的 401/403 鉴权失败。
3. **分隔符不匹配**：Windows `File.getAbsolutePath()` 输出反斜杠，DB 统一存正斜杠，精确匹配失败进一步放大兜底路径。

叠加结果：远端项目【拉取】按钮的异步任务异常只打日志、不落库（不写 `clone_error`、不刷 `last_sync_at`），前端收到 200 误判成功，形成永久僵尸任务。

## 决策

1. **仓库本地真实路径**：以 `remote_project.full_path`（克隆成功时固化）为唯一事实源；仅旧数据无 `full_path` 时才按 `app.project_dir/remote-repos/<localPath>` 兜底推导。
2. **凭据**：只从 `remote_project` 表读取；找不到登记凭据直接抛异常并提示「到 项目管理 → 远端项目 补录」，**禁止任何全局/占位账号兜底**。
3. **路径匹配**：`findByPath` 入参统一 `PathUtils.normalize()`（`\`→`/`、去尾斜杠），并保留末段目录名匹配以兼容无 `full_path` 的旧数据。
4. **异步任务可观测**：拉取失败写 `clone_error`（保持 `clone_status=CLONED` 可重试），成功刷新 `last_sync_at` 并清掉历史错误。

## 后果

- **正向**：鉴权链路可审计、失败可感知、不再出现静默 401；异步任务状态落库可观测。
- **代价**：存量无凭据的仓库必须主动补录，不会再自动使用共享账号——这是有意为之的权限收紧。
