package com.huawei.hisi.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.repository.RuntimeRepository;
import com.huawei.hisi.repository.ScheduleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 平台级定时自动化（v7.0 M2.5）：一次性/周期触发任务（分析/建图/修复）。
 * 可暂停（active=0 不再触发）/删除（执行记录保留可查）。
 * issue 级时间调度由唤醒规则覆盖，本服务只做平台级。
 */
@Slf4j
@Service
public class ScheduleService {

    public static final String TRIGGER_ONCE = "once";
    public static final String TRIGGER_PERIODIC = "periodic";
    public static final List<String> WORK_KINDS = List.of("analysis", "kg_build", "fix");

    private final ScheduleRepository scheduleRepository;
    private final RuntimeRepository runtimeRepository;
    private final ObjectMapper objectMapper;

    public ScheduleService(ScheduleRepository scheduleRepository, RuntimeRepository runtimeRepository,
                           ObjectMapper objectMapper) {
        this.scheduleRepository = scheduleRepository;
        this.runtimeRepository = runtimeRepository;
        this.objectMapper = objectMapper;
    }

    public ScheduleRepository.Schedule create(String name, String workKind, String triggerKind,
                                              String condition, Long agentId, Long issueId) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("名称不能为空");
        }
        if (!WORK_KINDS.contains(workKind)) {
            throw new IllegalArgumentException("workKind 只允许 " + WORK_KINDS);
        }
        if (!TRIGGER_ONCE.equals(triggerKind) && !TRIGGER_PERIODIC.equals(triggerKind)) {
            throw new IllegalArgumentException("triggerKind 只允许 once/periodic");
        }
        Map<String, Object> parsed = parse(condition);
        if (TRIGGER_ONCE.equals(triggerKind) && parsed.get("at") == null) {
            throw new IllegalArgumentException("once 的 condition 必须含 at（Unix 秒）");
        }
        if (TRIGGER_PERIODIC.equals(triggerKind) && parsed.get("intervalSeconds") == null) {
            throw new IllegalArgumentException("periodic 的 condition 必须含 intervalSeconds");
        }
        return scheduleRepository.create(name, workKind, triggerKind,
                condition == null ? "{}" : condition, agentId, issueId);
    }

    public List<ScheduleRepository.Schedule> list() {
        return scheduleRepository.findAll();
    }

    public List<ScheduleRepository.ScheduleRun> runs(Long scheduleId) {
        return scheduleRepository.listRuns(scheduleId);
    }

    public boolean pause(Long scheduleId) {
        if (scheduleRepository.findById(scheduleId).isEmpty()) {
            return false;
        }
        scheduleRepository.setActive(scheduleId, false);
        return true;
    }

    public boolean resume(Long scheduleId) {
        if (scheduleRepository.findById(scheduleId).isEmpty()) {
            return false;
        }
        scheduleRepository.setActive(scheduleId, true);
        return true;
    }

    public boolean delete(Long scheduleId) {
        return scheduleRepository.delete(scheduleId);
    }

    /** 触发：为绑定 agent 创建平台任务 + 记录执行；一次性触发即暂停。 */
    public void fire(ScheduleRepository.Schedule schedule) {
        try {
            // 2026-12-21：绑定的智能体已经被删了——建出来的任务永远没人认领，不如不建：记一条执行记录、把规则停掉
            // （不停的话一次性规则每到点都会再试一次）。没绑智能体的规则不归这里管（界面上叫「默认智能体」）
            if (runtimeRepository.agentWasDeleted(schedule.agentId())) {
                scheduleRepository.recordRun(schedule.id(), null, "failed", "绑定的智能体已被删除，规则已停用");
                scheduleRepository.setActive(schedule.id(), false);
                log.warn("[Schedule] 定时任务 {}「{}」已停用：绑定的智能体 {} 已被删除", schedule.id(), schedule.name(),
                        schedule.agentId());
                return;
            }
            RuntimeRepository.TaskRow task = runtimeRepository.createTask(
                    schedule.agentId(), schedule.issueId(), null);
            scheduleRepository.recordRun(schedule.id(), task.id(), "fired", null);
            // 系统消息（Piora 内核借鉴 P3）：转录里留一条「谁在什么时间触发」；恢复对账按 dedup_key 判投递过没有
            runtimeRepository.appendSystemMessage(task.id(), "schedule:" + schedule.id(),
                    "定时任务「" + schedule.name() + "」触发，创建了本任务。");
            scheduleRepository.markRun(schedule.id(), System.currentTimeMillis() / 1000);
            if (TRIGGER_ONCE.equals(schedule.triggerKind())) {
                scheduleRepository.setActive(schedule.id(), false);
            }
            log.info("[Schedule] 定时触发 schedule={} work={} task={}", schedule.id(), schedule.workKind(), task.id());
        } catch (Exception e) {
            scheduleRepository.recordRun(schedule.id(), null, "failed", e.getMessage());
            log.warn("[Schedule] 定时触发失败 schedule={}: {}", schedule.id(), e.getMessage());
        }
    }

    /** 周期扫描：一次性到期触发；周期按 interval 到点触发。 */
    public void sweep() {
        long now = System.currentTimeMillis() / 1000;
        for (ScheduleRepository.Schedule schedule : scheduleRepository.listActive()) {
            Map<String, Object> condition = parse(schedule.condition());
            try {
                if (TRIGGER_ONCE.equals(schedule.triggerKind())) {
                    long at = Long.parseLong(String.valueOf(condition.getOrDefault("at", "0")));
                    if (at > 0 && at <= now) {
                        fire(schedule);
                    }
                } else if (TRIGGER_PERIODIC.equals(schedule.triggerKind())) {
                    long interval = Long.parseLong(String.valueOf(condition.getOrDefault("intervalSeconds", "0")));
                    if (interval <= 0) {
                        continue;
                    }
                    long last = schedule.lastRunAt() == null ? 0 : schedule.lastRunAt();
                    if (now - last >= interval) {
                        fire(schedule);
                    }
                }
            } catch (NumberFormatException e) {
                log.debug("[Schedule] 条件解析失败 schedule={}", schedule.id());
            }
        }
    }

    private Map<String, Object> parse(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }
}
