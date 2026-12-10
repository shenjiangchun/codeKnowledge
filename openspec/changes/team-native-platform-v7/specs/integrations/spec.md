# integrations Specification

## ADDED Requirements

### Requirement: CodeHub GitLab 兼容客户端

系统 MUST 在内网适配骨架内原生实现 CodeHub 的 GitLab 兼容客户端（仓库/分支/合并请求/webhook 四组接口），先以本地模拟件完成端到端，真机联调待内网资源（不晚于终审）；不兼容接口必须记录并抽象。

#### Scenario: 模拟件全链
- **WHEN** 用本地模拟 CodeHub 跑通"建分支 → 建 MR → 合并 → webhook 回传"
- **THEN** 平台正确联动 issue 状态
- **并且** 真机接口差异清单随联调补充

### Requirement: WeLink 与邮件推送

系统 MUST 经渠道抽象把四类事件（待我决策 / 指派给我 / 运行失败 / MR 待评审）推送到 WeLink（群机器人）与邮件（SMTP），消息带深链；渠道接口预留其它内网平台。

#### Scenario: 四类事件推送
- **WHEN** 任意一类事件发生
- **THEN** WeLink/邮件模拟件（或真实渠道）收到对应推送，正文含可点击深链
- **并且** 推送失败重试一次并记日志，不阻塞业务

### Requirement: MR webhook 联动

系统 MUST 校验 webhook 签名并联动：MR 创建 → issue 置 in_review；MR 合并 → issue 置 done（技术债清零）。（与 agent-runtime 的 webhook 触发为同一链路：本条管渠道级签名校验与幂等，状态推进语义见 agent-runtime。）

#### Scenario: 签名校验
- **WHEN** 收到签名不符或重复投递的 webhook
- **THEN** 事件被丢弃（重复投递幂等处理），不产生错误状态变更
- **并且** 合法事件按规则推进状态
