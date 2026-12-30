package com.huawei.hisi.fixengine.service;

import com.huawei.hisi.fixengine.repository.FixSessionRepository;
import com.huawei.hisi.ram.repository.AgentSessionRepository;
import com.huawei.hisi.repository.LogAnalysisRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 2026-12-31 探索发现：POST /api/fix/sessions?reportId=999999999 对不存在的报告也创建
 * fix_session / agent_session / 分支并返回成功，后台 flow 随后以 ERROR 收尾。
 * 现在先校验报告存在，否则抛 IllegalArgumentException（全局处理器映射 400）。
 */
@DisplayName("FixOrchestrator 启动校验")
class FixOrchestratorValidationTest {

    @Test
    @DisplayName("报告不存在时不创建任何会话/分支，直接抛 IllegalArgumentException")
    void startSessionRejectsMissingReport() {
        FixSessionRepository fixRepo = mock(FixSessionRepository.class);
        AgentSessionRepository agentRepo = mock(AgentSessionRepository.class);
        FixFlowRunner runner = mock(FixFlowRunner.class);
        LogAnalysisRepository reportRepo = mock(LogAnalysisRepository.class);
        when(reportRepo.findById(999999999L)).thenReturn(null);
        FixOrchestrator orchestrator = new FixOrchestrator(fixRepo, agentRepo, runner, reportRepo);

        assertThatThrownBy(() -> orchestrator.startSession(999999999L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("报告不存在");

        verify(fixRepo, never()).save(any());
        verify(agentRepo, never()).save(any());
    }
}
