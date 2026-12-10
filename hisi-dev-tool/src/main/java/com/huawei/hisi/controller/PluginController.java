package com.huawei.hisi.controller;

import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.PluginRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 插件系统（v7.0 M5.5）：列表登录可见；上传/安装/启用禁用/删除仅管理员（AdminOnlyInterceptor 兜底）。
 * 同名上传 = 新版本（版本 +1）；禁用后 agent 绑定加载跳过（见 HiSiChainEngine.boundPlugins）。
 */
@RestController
@RequestMapping("/api/team/plugins")
@RequiredArgsConstructor
public class PluginController {

    private final PluginRepository pluginRepository;

    @GetMapping
    public ApiResponse<List<PluginRepository.Plugin>> list() {
        return ApiResponse.success(pluginRepository.findAll());
    }

    @PostMapping
    public ApiResponse<PluginRepository.Plugin> install(@RequestBody Map<String, Object> body) {
        String name = body.get("name") == null ? null : String.valueOf(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<PluginRepository.Plugin>builder().code(400).message("插件名不能为空").build();
        }
        return ApiResponse.success(pluginRepository.install(name.trim(),
                body.get("content") == null ? "" : String.valueOf(body.get("content")),
                str(body.get("createdBy"))));
    }

    @PostMapping("/{id}/enable")
    public ApiResponse<Void> enable(@PathVariable Long id) {
        return pluginRepository.setEnabled(id, true) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("插件不存在").build();
    }

    @PostMapping("/{id}/disable")
    public ApiResponse<Void> disable(@PathVariable Long id) {
        return pluginRepository.setEnabled(id, false) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("插件不存在").build();
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable Long id) {
        return pluginRepository.delete(id) ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("插件不存在").build();
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
