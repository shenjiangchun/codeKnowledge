package com.huawei.hisi.service;

import com.huawei.hisi.model.Project;
import com.huawei.hisi.repository.ProjectRepository;
import com.huawei.hisi.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 项目可及性裁决（v6.0 team-platform 2.1）：路径翻译层与后续 MCP 面共用的「调用者能否读该项目」。
 * 口径（design §5）：全局超管 = HiSi ADMIN，全部可及；项目负责人 / 成员可读本项目；其余拒绝。
 */
@Service
@RequiredArgsConstructor
public class ProjectAccessService {

    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;

    /** 调用者身份。页面 / JWT 调用取自 SecurityContext；运行时令牌（Phase 3.3）落成其所属成员。 */
    public record Caller(String username, boolean admin) {
    }

    public enum Decision {
        OK, PROJECT_NOT_FOUND, FORBIDDEN
    }

    /** 裁决结果：OK 时带项目条目，其余不带（不向无权者泄露项目信息）。 */
    public record Grant(Decision decision, Project project) {

        public static Grant of(Decision decision) {
            return new Grant(decision, null);
        }

        public boolean isOk() {
            return decision == Decision.OK;
        }
    }

    /** 读可及：ADMIN 全部；否则要求是该项目成员（LEAD 或 MEMBER）。 */
    public Grant authorizeRead(Caller caller, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return Grant.of(Decision.PROJECT_NOT_FOUND);
        }
        Optional<Project> found = projectRepository.findById(projectId);
        if (found.isEmpty()) {
            return Grant.of(Decision.PROJECT_NOT_FOUND);
        }
        if (caller == null || caller.username() == null) {
            return Grant.of(Decision.FORBIDDEN);
        }
        if (caller.admin()) {
            return new Grant(Decision.OK, found.get());
        }
        boolean member = userRepository.findByUsername(caller.username())
                .flatMap(user -> projectRepository.findMember(projectId, user.id()))
                .isPresent();
        return member ? new Grant(Decision.OK, found.get()) : Grant.of(Decision.FORBIDDEN);
    }
}
