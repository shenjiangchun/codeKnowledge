package com.huawei.hisi.project.remote.service;

import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.MergeResult;
import org.eclipse.jgit.api.PullResult;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.FetchResult;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * JGit pull 单一实现（2026-12-29 收编远端调度器时抽出）：GitController 的 /api/git/pull 与
 * 仓库刷新调度器共用同一份逻辑——凭据只来自 SQLite remote_project 表（单一事实源），
 * 本地不干净拒绝 pull，merge 结果/同步状态口径一致。
 */
@Slf4j
@Service
public class GitPullService {

    private final RemoteProjectService remoteProjectService;

    public GitPullService(RemoteProjectService remoteProjectService) {
        this.remoteProjectService = remoteProjectService;
    }

    /** pull 结果：{@code detail} 是 /api/git/pull 的同款响应字段，{@code changed} 表示带回了新提交。 */
    public record PullOutcome(String path, boolean successful, String branch, String message,
                              boolean changed, boolean exception, Map<String, Object> detail) {
        public static PullOutcome failed(String path, String message) {
            return new PullOutcome(path, false, null, message, false, true,
                    Map.of("successful", false, "message", message));
        }
    }

    public PullOutcome pull(String path) {
        try (Git git = Git.open(new File(path))) {
            Repository repository = git.getRepository();
            String branch = getCurrentBranch(git);

            // 先检查本地状态：有未提交改动拒绝 pull（避免把工具自己的产物带进合并）
            Status status = git.status().call();
            if (!status.isClean()) {
                Map<String, Object> response = new HashMap<>();
                response.put("successful", false);
                response.put("branch", branch);
                response.put("message", "本地有未提交的修改，无法执行 pull。请先提交或暂存本地修改。");
                response.put("modified", new ArrayList<>(status.getModified()));
                response.put("untracked", new ArrayList<>(status.getUntracked()));
                return new PullOutcome(path, false, branch,
                        "本地有未提交的修改，无法执行 pull", false, false, response);
            }

            FetchResult fetchResult = git.fetch()
                    .setCredentialsProvider(credentialsProvider(path))
                    .call();

            String remoteBranchRef = "refs/remotes/origin/" + branch;
            Ref remoteRef = repository.exactRef(remoteBranchRef);
            if (remoteRef == null) {
                remoteRef = repository.exactRef("refs/remotes/origin/HEAD");
                if (remoteRef != null && remoteRef.isSymbolic()) {
                    remoteBranchRef = remoteRef.getTarget().getName();
                    remoteRef = repository.exactRef(remoteBranchRef);
                }
            }

            PullResult pullResult = git.pull()
                    .setCredentialsProvider(credentialsProvider(path))
                    .call();

            Map<String, Object> response = new HashMap<>();
            response.put("successful", pullResult.isSuccessful());
            response.put("branch", branch);

            boolean changed = false;
            MergeResult mergeResult = pullResult.getMergeResult();
            if (mergeResult != null) {
                MergeResult.MergeStatus mergeStatus = mergeResult.getMergeStatus();
                response.put("mergeStatus", mergeStatus.name());
                response.put("message", mergeStatusMessage(mergeStatus));

                if (mergeStatus == MergeResult.MergeStatus.CONFLICTING) {
                    response.put("conflicts", mergeResult.getConflicts());
                    response.put("successful", false);
                } else if (mergeStatus == MergeResult.MergeStatus.FAST_FORWARD
                        || mergeStatus == MergeResult.MergeStatus.MERGED) {
                    response.put("successful", true);
                    List<String> commitIds = new ArrayList<>();
                    for (ObjectId oid : mergeResult.getMergedCommits()) {
                        commitIds.add(oid.getName().substring(0, 8));
                    }
                    response.put("newCommits", commitIds);
                    changed = !commitIds.isEmpty();
                } else if (mergeStatus == MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
                    response.put("message", "本地已是最新，无需合并");
                }
            } else {
                response.put("message", "Fetch 完成，但未执行 Merge。请检查分支追踪配置。");
                response.put("fetchUpdates", fetchResult.getTrackingRefUpdates().size());
            }

            if (remoteRef != null) {
                ObjectId localHead = repository.resolve("HEAD");
                ObjectId remoteHead = remoteRef.getObjectId();
                response.put("localHead", localHead != null ? localHead.getName().substring(0, 8) : "unknown");
                response.put("remoteHead", remoteHead != null ? remoteHead.getName().substring(0, 8) : "unknown");
                response.put("synced", localHead != null && remoteHead != null && localHead.equals(remoteHead));
                if (localHead == null || remoteHead == null || !localHead.equals(remoteHead)) {
                    changed = true; // 远端有本地没有的提交（即使 pull 未产生 merge 记录）
                }
            }

            log.info("[GitPull] {}: successful={}, branch={}, changed={}",
                    path, pullResult.isSuccessful(), branch, changed);
            return new PullOutcome(path, pullResult.isSuccessful(), branch,
                    String.valueOf(response.get("message")), changed, false, response);
        } catch (Exception e) {
            log.error("[GitPull] Failed for {}: {}", path, e.getMessage());
            return PullOutcome.failed(path, "Failed to pull: " + e.getMessage());
        }
    }

    private static String getCurrentBranch(Git git) throws Exception {
        return git.getRepository().getBranch();
    }

    private String mergeStatusMessage(MergeResult.MergeStatus status) {
        if (status == MergeResult.MergeStatus.FAST_FORWARD) {
            return "Fast-forward 合并成功";
        } else if (status == MergeResult.MergeStatus.MERGED) {
            return "已合并远程更新";
        } else if (status == MergeResult.MergeStatus.ALREADY_UP_TO_DATE) {
            return "本地已是最新";
        } else if (status == MergeResult.MergeStatus.CONFLICTING) {
            return "存在冲突，请人工解决";
        }
        return status.name();
    }

    private CredentialsProvider credentialsProvider(String path) {
        // 凭据只来自 SQLite remote_project 表（单一事实源）。
        // 找不到登记凭据直接抛异常，提示去远端项目页补录——禁止 placeholder/全局账号兜底（兜底会静默 401）。
        if (path != null && !path.isBlank()) {
            Optional<CredentialsProvider> projectCreds = remoteProjectService.resolveCredentialsByPath(path);
            if (projectCreds.isPresent()) {
                return projectCreds.get();
            }
        }
        throw new IllegalStateException(
                "该仓库未在远端项目页登记凭据：path=" + path + "，请到 项目管理 → 远端项目 补录后再试"
        );
    }
}
