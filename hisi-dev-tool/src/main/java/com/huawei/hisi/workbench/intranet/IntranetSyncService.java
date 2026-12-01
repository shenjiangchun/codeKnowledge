package com.huawei.hisi.workbench.intranet;

import com.huawei.hisi.workbench.model.WorkbenchItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 内网平台待办聚合 —— 挂进 {@code DebtItemSyncService.sync()} 的第三条候选来源。
 * 没有启用平台时返回空列表，同步链路行为与之前完全一致。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IntranetSyncService {

    private final IntranetPlatformRegistry registry;

    /** 聚合所有启用内网平台的待办候选。 */
    public List<WorkbenchItem> syncIntranet() {
        List<WorkbenchItem> items = registry.pullAll();
        if (!items.isEmpty()) {
            log.info("[Intranet] 拉取到候选 {} 条", items.size());
        }
        return items;
    }
}
