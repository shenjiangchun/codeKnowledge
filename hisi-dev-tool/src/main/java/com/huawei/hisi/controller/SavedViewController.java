package com.huawei.hisi.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.repository.SavedViewRepository;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 保存视图（v7.0 M1.6）：本人可见的筛选组合，命名/恢复/重命名/删除。
 * 登录可读（/api/team/** 读闸），写操作本人可见由 owner 字段约束。
 */
@Slf4j
@RestController
@RequestMapping("/api/team/views")
@RequiredArgsConstructor
public class SavedViewController {

    private final SavedViewRepository savedViewRepository;
    private final ObjectMapper objectMapper;

    private String ownerOf(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        return ctx == null ? null : ctx.username();
    }

    @GetMapping
    public ApiResponse<List<SavedViewRepository.SavedView>> list(HttpServletRequest request) {
        String owner = ownerOf(request);
        if (owner == null) {
            return ApiResponse.<List<SavedViewRepository.SavedView>>builder().code(401).message("请先登录").build();
        }
        return ApiResponse.success(savedViewRepository.listByOwner(owner));
    }

    @PostMapping
    public ApiResponse<SavedViewRepository.SavedView> create(HttpServletRequest request,
                                                             @RequestBody Map<String, Object> body) {
        String owner = ownerOf(request);
        if (owner == null) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(401).message("请先登录").build();
        }
        String name = str(body.get("name"));
        if (name == null || name.isBlank()) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(400).message("视图名不能为空").build();
        }
        String filters = toJson(body.get("filters"));
        if (filters == null) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(400).message("filters 非法").build();
        }
        return ApiResponse.success(savedViewRepository.create(owner, name.trim(), filters));
    }

    @PutMapping("/{id}")
    public ApiResponse<SavedViewRepository.SavedView> update(HttpServletRequest request, @PathVariable Long id,
                                                             @RequestBody Map<String, Object> body) {
        String owner = ownerOf(request);
        if (owner == null) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(401).message("请先登录").build();
        }
        String name = str(body.get("name"));
        String filters = toJson(body.get("filters"));
        if (name == null || name.isBlank() || filters == null) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(400).message("name/filters 非法").build();
        }
        boolean ok = savedViewRepository.update(id, owner, name.trim(), filters);
        if (!ok) {
            return ApiResponse.<SavedViewRepository.SavedView>builder().code(404).message("视图不存在").build();
        }
        return ApiResponse.success(savedViewRepository.findById(id).orElse(null));
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable Long id) {
        String owner = ownerOf(request);
        if (owner == null) {
            return ApiResponse.<Void>builder().code(401).message("请先登录").build();
        }
        boolean removed = savedViewRepository.delete(id, owner);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("视图不存在").build();
    }

    private String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
