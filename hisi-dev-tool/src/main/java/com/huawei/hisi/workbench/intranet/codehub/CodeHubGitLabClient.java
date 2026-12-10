package com.huawei.hisi.workbench.intranet.codehub;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * CodeHub GitLab 兼容客户端实现（v7.0 M3.1）。
 *
 * <p>四组接口照 GitLab API v4 子集实现；鉴权 = PRIVATE-TOKEN 头。真机联调待内网资源，先以模拟件端到端。
 * 不兼容面（如实记录，待真机确认后补差异表）：</p>
 * <ul>
 *   <li>CodeHub 的 project 标识可能不是 GitLab 的数字 id（可能为 path 编码）——建分支/MR 的 :id 段
 *       目前直传调用方给定的 projectId，真机若为 path 需 URL 编码（createBranch 已做编码，MR 同）</li>
 *   <li>CodeHub MR 的 state 字段名/枚举值与 GitLab 的 opened/merged 可能不同——webhook 联动层
 *      已在 2.6 按 GitLab 口径实现，真机差异在 webhook 报文适配层处理</li>
 *   <li>webhook 注册的 events 枚举（push/merge_request）真机可能为中文码表——目前直传字符串</li>
 * </ul>
 */
@Slf4j
@Component
public class CodeHubGitLabClient implements CodeHubClient {

    private final CodeHubProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CodeHubGitLabClient(CodeHubProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean isConfigured() {
        return properties.isEnabled() && properties.getBaseUrl() != null && !properties.getBaseUrl().isBlank()
                && properties.getToken() != null && !properties.getToken().isBlank();
    }

    @Override
    public List<Map<String, Object>> listProjects() {
        return getList("/api/v4/projects");
    }

    @Override
    public Map<String, Object> createBranch(String projectId, String branch, String ref) {
        String path = "/api/v4/projects/" + encode(projectId) + "/repository/branches";
        return post(path, Map.of("branch", branch, "ref", ref == null ? properties.getDefaultTargetBranch() : ref));
    }

    @Override
    public Map<String, Object> createMergeRequest(String projectId, String sourceBranch, String targetBranch, String title) {
        String path = "/api/v4/projects/" + encode(projectId) + "/merge_requests";
        return post(path, Map.of(
                "source_branch", sourceBranch,
                "target_branch", targetBranch == null ? properties.getDefaultTargetBranch() : targetBranch,
                "title", title));
    }

    @Override
    public List<Map<String, Object>> listMergeRequests(String projectId) {
        return getList("/api/v4/projects/" + encode(projectId) + "/merge_requests");
    }

    @Override
    public Map<String, Object> createWebhook(String projectId, String url, String secret, String events) {
        String path = "/api/v4/projects/" + encode(projectId) + "/hooks";
        return post(path, Map.of("url", url, "token", secret == null ? "" : secret,
                "merge_requests_events", true, "push_events", false,
                "note", events == null ? "merge_request" : events));
    }

    // ──────────────────────────── HTTP 基座 ────────────────────────────

    private List<Map<String, Object>> getList(String path) {
        try {
            HttpURLConnection conn = open("GET", path);
            int status = conn.getResponseCode();
            String body = read(conn, status);
            if (status / 100 != 2) {
                log.warn("[CodeHub] GET {} 失败 status={} body={}", path, status, body);
                return List.of();
            }
            return objectMapper.readValue(body, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            log.warn("[CodeHub] GET {} 异常: {}", path, e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> post(String path, Map<String, Object> form) {
        try {
            HttpURLConnection conn = open("POST", path);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] payload = encodeForm(form).getBytes(StandardCharsets.UTF_8);
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int status = conn.getResponseCode();
            String body = read(conn, status);
            if (status / 100 != 2) {
                throw new IOException("CodeHub 响应 " + status + ": " + body);
            }
            return objectMapper.readValue(body, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            throw new IllegalStateException("CodeHub 请求失败: " + path + " — " + e.getMessage(), e);
        }
    }

    private HttpURLConnection open(String method, String path) throws IOException {
        URI uri = URI.create(properties.getBaseUrl() + path);
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        conn.setRequestMethod(method);
        conn.setRequestProperty("PRIVATE-TOKEN", properties.getToken());
        conn.setConnectTimeout((int) properties.getConnectTimeoutMs());
        conn.setReadTimeout((int) properties.getReadTimeoutMs());
        return conn;
    }

    private String read(HttpURLConnection conn, int status) throws IOException {
        java.io.InputStream in = status / 100 == 2 ? conn.getInputStream() : conn.getErrorStream();
        if (in == null) {
            return "";
        }
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }

    private String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private String encodeForm(Map<String, Object> form) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Object> entry : form.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(encode(entry.getKey())).append('=')
                    .append(encode(String.valueOf(entry.getValue())));
        }
        return sb.toString();
    }
}
