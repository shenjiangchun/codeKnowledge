package com.huawei.hisi.knowledgegraph.service;

import com.huawei.hisi.knowledgegraph.link.CrossServiceLinker;
import com.huawei.hisi.knowledgegraph.model.GenerationTask;
import com.huawei.hisi.knowledgegraph.repository.GenerationTaskRepository;
import com.huawei.hisi.neo4j.repository.Neo4jServiceNodeRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 定时重算的任务记录：跑完后状态要是 COMPLETED、计数是写进去的边数。
 * 真机上踩到过「跑完了记录还停在 RUNNING、计数全 0」——完成之后又把内存里的旧实体 save 了一遍，把状态覆盖回去了。
 */
@DisplayName("跨服务重算：定时任务记录")
@ExtendWith(MockitoExtension.class)
class CrossServiceLinkSchedulerTest {

    @Mock
    private CrossServiceLinker linker;
    @Mock
    private com.huawei.hisi.knowledgegraph.link.CrossServiceFactReader factReader;
    @Mock
    private GenerationTaskRepository taskRepository;
    @Mock
    private Neo4jServiceNodeRepository serviceNodeRepository;

    @InjectMocks
    private CrossServiceLinkScheduler scheduler;

    @Test
    @DisplayName("全局重算完成：记录置为完成、计数 = 写进去的边数，分布写进说明列；不再回写旧实体")
    void completedTaskIsNotOverwrittenByStaleEntity() {
        GenerationTask task = GenerationTask.builder().taskType(CrossServiceLinkScheduler.TASK_TYPE)
                .projectPath(CrossServiceLinkScheduler.ALL_PROJECTS).status("RUNNING").build();
        when(taskRepository.insert(any(GenerationTask.class))).thenReturn(task);
        Map<String, Integer> byConfidence = new LinkedHashMap<>();
        byConfidence.put("EXACT", 3);
        byConfidence.put("INFERRED", 1);
        byConfidence.put("UNRESOLVED", 1);
        when(linker.relink(null, null)).thenReturn(new CrossServiceLinker.Result(4, 1, 0, 0, 5, byConfidence));

        Map<String, Object> r = scheduler.relinkAll("manual");

        assertEquals("DONE", r.get("status"));
        assertEquals(4, r.get("matched"));
        assertEquals(1, r.get("unresolved"));
        // 写进去的边都算成功：没对上的也落了占位边，不算任务失败（mock 的 insert 不会回填 id，所以 id 用 any）
        verify(taskRepository).updateCompleted(any(), eq(100), eq(5), eq(5), eq(0));
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(taskRepository).updateErrorMessage(any(), detail.capture());
        assertEquals(true, detail.getValue().contains("EXACT=3") && detail.getValue().contains("UNRESOLVED=1"), detail.getValue());
        // 关键：完成之后不能再把插入时的旧实体（RUNNING）存回去
        verify(taskRepository, never()).save(any(GenerationTask.class));
    }

    @Test
    @DisplayName("全局重算失败：记录置为失败并带上原因")
    void failedTaskIsMarkedFailed() {
        GenerationTask task = GenerationTask.builder().taskType(CrossServiceLinkScheduler.TASK_TYPE).status("RUNNING").build();
        when(taskRepository.insert(any(GenerationTask.class))).thenReturn(task);
        when(linker.relink(null, null)).thenThrow(new IllegalStateException("读取出站调用失败: boom"));

        Map<String, Object> r = scheduler.relinkAll("schedule");

        assertEquals("FAILED", r.get("status"));
        verify(taskRepository).updateFailed(any(), eq("读取出站调用失败: boom"));
        verify(taskRepository, never()).updateCompleted(any(), anyInt(), anyInt(), anyInt(), anyInt());
        verify(serviceNodeRepository, never()).count();
    }
}
