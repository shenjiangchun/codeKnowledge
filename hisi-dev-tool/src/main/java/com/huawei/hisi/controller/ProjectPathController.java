package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.service.PathTranslationException;
import com.huawei.hisi.service.PathTranslationService;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 路径翻译层的 API 面（v6.0 team-platform 2.1）：入参一律 {@code projectId + 仓库相对路径}，
 * 出参里的路径一律回译为仓库相对形式，规范绝对路径不出 API。
 *
 * <p>读接口，登录即可进入；能否读该项目由翻译层裁决（ADMIN 全部，否则要求是项目成员）。</p>
 *
 * <p>{@code path} 按 URL 编码传（查询串里的 {@code +} 会被解码成空格，文件名含 {@code +} 时须编码为
 * {@code %2B}）；中文与空格原样保留。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/team/projects")
@RequiredArgsConstructor
public class ProjectPathController {

    private final PathTranslationService pathTranslationService;

    /** 入向翻译（可重复传 path）：同一文件的多种写法（大小写 / 反斜杠 / 重复斜杠）归到同一条。 */
    @GetMapping("/{projectId}/paths/resolve")
    public ApiResponse<PathTranslationService.BulkResolution> resolve(HttpServletRequest request,
                                                                       @PathVariable String projectId,
                                                                       @RequestParam("path") List<String> path) {
        try {
            return ApiResponse.success(pathTranslationService.resolve(caller(request), projectId, path));
        } catch (PathTranslationException e) {
            return rejected(request, projectId, e);
        }
    }

    /** 相对路径查图谱：翻译为规范路径执行查询，结果里的路径回译为仓库相对形式；图谱没有返回「未收录」。 */
    @GetMapping("/{projectId}/graph/file")
    public ApiResponse<PathTranslationService.Lookup> lookupFile(HttpServletRequest request,
                                                                  @PathVariable String projectId,
                                                                  @RequestParam("path") String path) {
        try {
            return ApiResponse.success(pathTranslationService.lookupFile(caller(request), projectId, path));
        } catch (PathTranslationException e) {
            return rejected(request, projectId, e);
        }
    }

    private static ProjectAccessService.Caller caller(HttpServletRequest request) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        return ctx == null ? null : new ProjectAccessService.Caller(ctx.username(), ctx.isAdmin());
    }

    private static <T> ApiResponse<T> rejected(HttpServletRequest request, String projectId,
                                                PathTranslationException e) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        log.warn("[PathTranslate] 拒绝 user={} project={} code={} reason={}",
                ctx != null ? ctx.username() : null, projectId, e.code(), e.getMessage());
        return ApiResponse.error(e.code(), e.getMessage());
    }
}
