package com.huawei.hisi.workbench.event;

/**
 * 工作台待办完成了一轮汇总并落库（定时与手动触发都算）。
 * 监听方据此做后续处理，例如把新增待办映射成技术债 issue——不必等下一次重启。
 *
 * @param created 本轮新增的待办条数（已有条目的内容更新不计入）
 */
public record WorkbenchItemsSyncedEvent(int created) {
}
