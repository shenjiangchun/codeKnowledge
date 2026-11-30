package com.huawei.hisi.llmgateway;

import com.huawei.hisi.model.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 网关状态（调限流参数与排障用）：各通道在途/排队/冷却/429 计数。
 */
@RestController
@RequestMapping("/api/llm-gateway")
public class LlmGatewayStatusController {

    private final LlmGateway gateway;

    public LlmGatewayStatusController(LlmGateway gateway) {
        this.gateway = gateway;
    }

    @GetMapping("/status")
    public ApiResponse<Map<String, Map<String, Object>>> status() {
        return ApiResponse.success(gateway.status());
    }
}
