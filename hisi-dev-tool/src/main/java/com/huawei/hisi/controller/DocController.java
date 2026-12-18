package com.huawei.hisi.controller;

import com.huawei.hisi.config.SecurityContext;
import com.huawei.hisi.model.ApiResponse;
import com.huawei.hisi.model.TeamIssue;
import com.huawei.hisi.repository.DocRepository;
import com.huawei.hisi.repository.IssueRepository;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import com.huawei.hisi.service.ProjectAccessService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 项目协作文档（v7.0 M5.4）：项目成员可读可建；编辑、删除仅作者与管理员（revision 防覆盖 409）；@#N 引用 issue（详情解析）。
 */
@RestController
@RequestMapping("/api/team/projects/{projectId}/docs")
@RequiredArgsConstructor
public class DocController {

    private static final Pattern ISSUE_REF = Pattern.compile("@#(\\d+)");

    private final DocRepository docRepository;
    private final IssueRepository issueRepository;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ProjectAccessService accessService;

    private ApiResponse<Void> gate(HttpServletRequest request, String projectId) {
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        ProjectAccessService.Grant grant = accessService.authorizeRead(
                new ProjectAccessService.Caller(ctx == null ? null : ctx.username(),
                        ctx != null && ctx.isAdmin()),
                projectId);
        if (grant.decision() == ProjectAccessService.Decision.PROJECT_NOT_FOUND) {
            return ApiResponse.<Void>builder().code(404).message("项目不存在").build();
        }
        if (grant.decision() == ProjectAccessService.Decision.FORBIDDEN) {
            return ApiResponse.<Void>builder().code(403).message("无权访问该项目").build();
        }
        return null;
    }

    private boolean isMember(String projectId, SecurityContext ctx) {
        if (ctx == null || ctx.username() == null) {
            return false;
        }
        Long userId = userRepository.findByUsername(ctx.username())
                .map(UserRepository.UserWithPassword::id).orElse(null);
        if (userId == null) {
            return false;
        }
        return projectRepository.findMember(projectId, userId)
                .map(m -> ProjectRepository.STATUS_APPROVED.equals(m.status())).orElse(false);
    }

    @GetMapping
    public ApiResponse<List<DocRepository.Doc>> list(HttpServletRequest request, @PathVariable String projectId) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<List<DocRepository.Doc>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        return ApiResponse.success(docRepository.listByProject(projectId));
    }

    @PostMapping
    public ApiResponse<DocRepository.Doc> create(HttpServletRequest request, @PathVariable String projectId,
                                                 @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<DocRepository.Doc>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isMember(projectId, ctx)) {
            return ApiResponse.<DocRepository.Doc>builder().code(403).message("仅项目成员可创建文档").build();
        }
        String title = body.get("title") == null ? null : String.valueOf(body.get("title"));
        if (title == null || title.isBlank()) {
            return ApiResponse.<DocRepository.Doc>builder().code(400).message("标题不能为空").build();
        }
        return ApiResponse.success(docRepository.create(projectId, title.trim(),
                body.get("content") == null ? "" : String.valueOf(body.get("content")),
                ctx == null ? null : ctx.username()));
    }

    /** 详情：@#N 引用解析为 issue 摘要（引用可验证）。 */
    @GetMapping("/{id}")
    public ApiResponse<Map<String, Object>> detail(HttpServletRequest request, @PathVariable String projectId,
                                                   @PathVariable Long id) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Map<String, Object>>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        Optional<DocRepository.Doc> doc = docRepository.findById(id);
        if (doc.isEmpty() || !projectId.equals(doc.get().projectId())) {
            return ApiResponse.<Map<String, Object>>builder().code(404).message("文档不存在").build();
        }
        List<Map<String, Object>> references = new ArrayList<>();
        Matcher matcher = ISSUE_REF.matcher(doc.get().content() == null ? "" : doc.get().content());
        while (matcher.find()) {
            int identifier = Integer.parseInt(matcher.group(1));
            issueRepository.findByProjectAndIdentifier(projectId, identifier)
                    .ifPresent(issue -> references.add(Map.of(
                            "identifier", identifier, "issueId", issue.id(), "title", issue.title())));
        }
        return ApiResponse.success(Map.of("doc", doc.get(), "references", references));
    }

    @PutMapping("/{id}")
    public ApiResponse<DocRepository.Doc> update(HttpServletRequest request, @PathVariable String projectId,
                                                 @PathVariable Long id, @RequestBody Map<String, Object> body) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<DocRepository.Doc>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isMember(projectId, ctx)) {
            return ApiResponse.<DocRepository.Doc>builder().code(403).message("仅项目成员可编辑文档").build();
        }
        Optional<DocRepository.Doc> found = docRepository.findById(id);
        if (found.isEmpty() || !projectId.equals(found.get().projectId())) {
            return ApiResponse.<DocRepository.Doc>builder().code(404).message("文档不存在").build();
        }
        // 2026-12-15：默认是阅读视图，只有作者和管理员能改（以前任何成员都能改、能删）
        if (!canModify(found.get(), ctx)) {
            return ApiResponse.<DocRepository.Doc>builder().code(403)
                    .message("只有文档作者和管理员可以编辑").build();
        }
        int revision = body.get("revision") instanceof Number n ? n.intValue() : found.get().revision();
        String title = body.get("title") == null ? found.get().title() : String.valueOf(body.get("title"));
        String content = body.get("content") == null ? found.get().content() : String.valueOf(body.get("content"));
        boolean ok = docRepository.update(id, revision, title.trim(), content);
        if (!ok) {
            return ApiResponse.<DocRepository.Doc>builder().code(409).message("内容已被他人修改，请刷新后重试").build();
        }
        return ApiResponse.success(docRepository.findById(id).orElseThrow());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(HttpServletRequest request, @PathVariable String projectId,
                                    @PathVariable Long id) {
        ApiResponse<Void> gate = gate(request, projectId);
        if (gate != null) {
            return ApiResponse.<Void>builder().code(gate.getCode()).message(gate.getMessage()).build();
        }
        SecurityContext ctx = (SecurityContext) request.getAttribute(SecurityContext.ATTR_NAME);
        if (!isMember(projectId, ctx)) {
            return ApiResponse.<Void>builder().code(403).message("仅项目成员可删除文档").build();
        }
        Optional<DocRepository.Doc> found = docRepository.findById(id).filter(d -> projectId.equals(d.projectId()));
        if (found.isEmpty()) {
            return ApiResponse.<Void>builder().code(404).message("文档不存在").build();
        }
        if (!canModify(found.get(), ctx)) {
            return ApiResponse.<Void>builder().code(403).message("只有文档作者和管理员可以删除").build();
        }
        boolean removed = docRepository.delete(id);
        return removed ? ApiResponse.success(null)
                : ApiResponse.<Void>builder().code(404).message("文档不存在").build();
    }

    /** 文档只有作者和管理员能改、能删；其他成员只读。 */
    private boolean canModify(DocRepository.Doc doc, SecurityContext ctx) {
        return ctx != null && (ctx.isAdmin() || ctx.username() != null && ctx.username().equals(doc.author()));
    }
}
