package com.huawei.hisi.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * multica 控制面 HTTP 客户端（v6.0 team-platform，最小面：仅账号身份核验）。
 *
 * <p>核验端点 {@code GET /api/me} 接受成员 PAT（{@code mul_} 前缀）并返回
 * multica 身份（id/name/email），2026-12-07 PoC 实证。</p>
 */
@Slf4j
@Component
public class MulticaClient {

    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final OkHttpClient httpClient;

    public MulticaClient(ObjectMapper objectMapper,
                         @Value("${team.multica.base-url:http://127.0.0.1:8082}") String baseUrl) {
        this.objectMapper = objectMapper;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .build();
    }

    /** multica 身份（核验成功后）。 */
    public record MulticaIdentity(String userId, String email, String name) {
    }

    /**
     * 用成员 PAT 核验 multica 身份。
     *
     * @return 核验成功返回身份；PAT 无效返回 empty；multica 不可达抛异常
     */
    public MulticaIdentity verifyPat(String pat) throws MulticaUnreachableException {
        Request request = new Request.Builder()
                .url(baseUrl + "/api/me")
                .header("Authorization", "Bearer " + pat)
                .get()
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            if (response.code() == 401 || response.code() == 403) {
                return null;
            }
            if (response.code() != 200) {
                log.warn("[MulticaClient] /api/me 异常状态 {}", response.code());
                return null;
            }
            String body = response.body() != null ? response.body().string() : "";
            JsonNode node = objectMapper.readTree(body);
            String userId = node.path("id").asText(null);
            if (userId == null || userId.isBlank()) {
                log.warn("[MulticaClient] /api/me 响应缺 id: {}", body.substring(0, Math.min(120, body.length())));
                return null;
            }
            return new MulticaIdentity(userId,
                    node.path("email").asText(null),
                    node.path("name").asText(null));
        } catch (MulticaUnreachableException e) {
            throw e;
        } catch (Exception e) {
            throw new MulticaUnreachableException("multica 不可达: " + e.getMessage());
        }
    }

    /** multica 服务不可达（网络/超时/解析失败），区别于 PAT 无效。 */
    public static class MulticaUnreachableException extends RuntimeException {
        public MulticaUnreachableException(String message) {
            super(message);
        }
    }
}
