package com.huawei.hisi.runtime;

import com.huawei.hisi.repository.RuntimeRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 启动时兜底：还在排队、但智能体已经不存在的任务直接取消（2026-12-21）。
 *
 * <p>智能体被删除时，它名下排队中的任务现在由删除接口一并取消（AgentController）；
 * 这之前删掉智能体留下的任务没有人管——研究环境里 3 条任务排了 5 天，卡片上写着「智能体已不存在…可以取消」等人来点
 * （docs/23 §8.6；核对数据库后确认这 3 条其实是从头就没绑智能体，不是智能体被删）。这里每次启动扫一次，把两类都收掉：
 * 没有人会来认领这些任务，挂着只会一直占着队列位。
 * 只动排队中的；已被认领或在跑的有人管，不碰。
 */
@Slf4j
@Component
public class OrphanTaskJanitor {

    private final RuntimeRepository runtimeRepository;

    public OrphanTaskJanitor(RuntimeRepository runtimeRepository) {
        this.runtimeRepository = runtimeRepository;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            int cancelled = runtimeRepository.cancelQueuedNoAgentWillRun(
                    RuntimeRepository.ORPHAN_TASK_REASON, RuntimeRepository.NO_AGENT_TASK_REASON);
            if (cancelled > 0) {
                log.info("[OrphanTaskJanitor] 启动恢复：智能体已不存在 / 没绑智能体的排队任务自动取消 {} 条", cancelled);
            }
        } catch (Exception e) {
            log.warn("[OrphanTaskJanitor] 启动清理没有做成: {}", e.getMessage());
        }
    }
}
