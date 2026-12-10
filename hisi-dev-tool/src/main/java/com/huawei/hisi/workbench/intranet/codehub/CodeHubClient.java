package com.huawei.hisi.workbench.intranet.codehub;

import java.util.List;
import java.util.Map;

/**
 * CodeHub 客户端契约（v7.0 M3.1）：GitLab 兼容的 仓库/分支/合并请求/webhook 四组接口。
 *
 * <p>真机联调待内网资源；先以本地模拟件（GitLab 兼容子集）端到端验证。
 * 不兼容接口必须记录（见 {@link CodeHubGitLabClient} 类注释）。</p>
 */
public interface CodeHubClient {

    /** 仓库列表（GitLab GET /projects）。 */
    List<Map<String, Object>> listProjects();

    /** 建分支（GitLab POST /projects/:id/repository/branches）。返回响应 JSON。 */
    Map<String, Object> createBranch(String projectId, String branch, String ref);

    /** 建合并请求（GitLab POST /projects/:id/merge_requests）。返回响应 JSON（含 iid）。 */
    Map<String, Object> createMergeRequest(String projectId, String sourceBranch, String targetBranch, String title);

    /** 合并请求列表（GitLab GET /projects/:id/merge_requests）。 */
    List<Map<String, Object>> listMergeRequests(String projectId);

    /** 注册 webhook（GitLab POST /projects/:id/hooks）。返回响应 JSON（含 id）。 */
    Map<String, Object> createWebhook(String projectId, String url, String secret, String events);

    /** 是否可用（开关 + 配置完整）。 */
    boolean isConfigured();
}
