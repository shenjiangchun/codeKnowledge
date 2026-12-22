package com.huawei.hisi.workbench.service.stage;

import com.huawei.hisi.fixengine.executor.GitExecutor;
import com.huawei.hisi.fixengine.service.WorktreeService;
import com.huawei.hisi.workbench.service.StageContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 阶段 8 · 提交推送：在 worktree 分支上提交；用户确认方案时勾选了推送
 * （且全局开关打开）则推到 origin 同名分支。从不合并主干。
 */
@Slf4j
@Component
public class ShipStage implements StageHandler {

    private final WorktreeService worktreeService;
    private final GitExecutor gitExecutor;
    private final boolean pushEnabled;

    public ShipStage(WorktreeService worktreeService,
                     GitExecutor gitExecutor,
                     @Value("${workbench.fix.push-enabled:true}") boolean pushEnabled) {
        this.worktreeService = worktreeService;
        this.gitExecutor = gitExecutor;
        this.pushEnabled = pushEnabled;
    }

    @Override
    public String key() {
        return "ship";
    }

    @Override
    public StageOutcome execute(StageContext ctx) {
        Path worktree = Path.of(ctx.run().getWorktreePath());
        String message = "fix: " + ctx.item().getTitle() + "\n\n"
                + "自动修复（SDD 流程）\n"
                + "待办: " + ctx.item().getItemKey() + "\n"
                + "方案: " + ctx.run().getChosenOption();

        ctx.log("提交改动到分支 " + ctx.run().getBranchName());
        String commit;
        List<String> deliverable;
        try {
            // 哪些算改动，和取证 / 测试 / E2E 阶段用同一份规则（DevelopStage.changesIn：以 git 为准，构建产物目录不算），
            // 再去掉平台自己落在工作区里的文件。以前是 git add -A 一把全收：被分析项目没有 .gitignore 时，
            // 平台编译、起被测服务留下的 target/ 也进了交付分支（2026-12-20 真机：28 个文件，含 19.6 MB 的 jar）。
            deliverable = DevelopStage.changesIn(worktree).stream()
                    .filter(path -> !GitExecutor.isPlatformOwnPath(path))
                    .toList();
            commit = worktreeService.commit(ctx.run().getBranchName(), worktree.toString(), message, deliverable);
        } catch (Exception e) {
            return StageOutcome.failed("提交失败：" + e.getMessage());
        }
        if (commit == null) {
            return StageOutcome.failed("提交失败：未取到 commit");
        }
        ctx.run().setCommitHash(commit);
        ctx.log("提交完成：" + commit.substring(0, Math.min(8, commit.length())) + "（" + deliverable.size() + " 个文件）");

        boolean pushed = false;
        if (ctx.run().isPushRequested() && pushEnabled) {
            ctx.log("按你的选择推送到 origin");
            pushed = gitExecutor.push(worktree.toString(), ctx.run().getBranchName());
            ctx.log(pushed ? "已推送" : "推送失败（本地提交保留，可手动推送）");
        } else {
            ctx.log(ctx.run().isPushRequested() ? "全局推送开关关闭，仅本地提交" : "未勾选推送，仅本地提交");
        }
        if (!pushed) {
            // P8 修复（2026-12-22）：未推送时交付静默结束，盯修复的成员不知道下一步找谁（m2 体验轮）
            ctx.log("下一步：请联系项目负责人推送分支 " + ctx.run().getBranchName() + " 并合入（本平台不自动合并主干）");
        }
        ctx.run().setPushed(pushed);

        Map<String, Object> output = new LinkedHashMap<>();
        output.put("branch", ctx.run().getBranchName());
        output.put("commit", commit);
        output.put("pushed", pushed);
        output.put("worktree", ctx.run().getWorktreePath());
        output.put("files", deliverable);
        ctx.publish("ship", output);
        return StageOutcome.done(output);
    }
}
