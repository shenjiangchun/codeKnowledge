---
name: call-tree-triage
description: Phase2 精准定位：顺着调用链排查某个异常/缺陷的根因。任务给出入口与异常信息、要求顺调用链定位时使用。
metadata:
  version: "1.0.0"
  category: diagnosis
  tags: []
---

# 调用链精准定位

输入包含入口方法、异常类型与消息、以及预取的调用链上下文。

## 方法

1. 从入口开始沿调用链向下（kg_callees_tree），在每一层判断「异常最可能从这里产生」。
2. 对可疑方法读实现（kg_method_detail / 源码），重点看异常抛出点、参数校验、状态依赖。
3. 根因要落到「具体方法 + 具体行 + 为什么」；证据不足时给出候选并按可能性排序，不要硬猜一个。
4. 每个结论附证据（哪个工具、查到的什么）。

## 跨服务调用链（Feign / Dubbo / gRPC / RestTemplate / MQ）

调用链默认带出跨服务关系。`kg_callees_tree` / `kg_downstream` 返回的节点里，别的微服务的方法带 `serviceName`（与入口不在一个服务）；
边里 `remote=true` 的是跨服务弱依赖边：`callType` 是协议，`confidence` 说明这条边有多可靠。

- `EXACT`：接口全限定名 + 方法 + 参数类型与提供方契约逐字相等，可以直接采信。
- `INFERRED`：按「服务名 + 动词 + 路径模板」推定（消费方自己声明的 Feign、RestTemplate 调用）。进到目标方法后先确认路径确实对应。
- `AMBIGUOUS`：命中多个候选，全部列出，不要挑一个当真。
- `UNRESOLVED`：目标服务没建图或没对上入口，节点 `nodeType=ExternalService` 是占位。根因可能在那个服务里——要明确写出「链路在这里断开、目标未知」。

跨服务边界是排查重点：序列化 / 反序列化、超时与重试、参数透传、兜底逻辑。
需要往回追用 `kg_upstream`（从方法往上到入口）或 `kg_root_entries`（都默认跨服务，别的服务的入口标 `crossService=true`）；
只看某个方法调出去 / 调进来了哪些服务用 `kg_cross_service_deps`。

输出按 phase2 schema 的 JSON。
