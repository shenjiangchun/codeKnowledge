package com.huawei.hisi.eval;

import com.huawei.hisi.model.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 评测台 REST（无算力：回放模式 + 候选黄金集人工确认）。
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private final EvalService evalService;
    private final EvalRepository evalRepository;

    public EvalController(EvalService evalService, EvalRepository evalRepository) {
        this.evalService = evalService;
        this.evalRepository = evalRepository;
    }

    @GetMapping("/suites")
    public ApiResponse<List<String>> suites() {
        return ApiResponse.success(List.of("RAM_IMPACT", "WB_FIX"));
    }

    @PostMapping("/runs/{suite}")
    public ApiResponse<Map<String, Object>> runSuite(@PathVariable String suite) {
        return ApiResponse.success(evalService.runSuite(suite));
    }

    @GetMapping("/runs")
    public ApiResponse<List<Map<String, Object>>> runs() {
        return ApiResponse.success(evalRepository.listRuns(20));
    }

    @GetMapping("/runs/{id}")
    public ApiResponse<List<Map<String, Object>>> runResults(@PathVariable long id) {
        return ApiResponse.success(evalRepository.listResults(id));
    }

    @PostMapping("/candidates/refresh")
    public ApiResponse<Map<String, Object>> refreshCandidates() {
        return ApiResponse.success(evalService.collectCandidates());
    }

    @GetMapping("/candidates")
    public ApiResponse<List<Map<String, Object>>> candidates() {
        return ApiResponse.success(evalRepository.listCandidates("NEW"));
    }

    /** 人工确认候选 → 转成启用用例；拒绝 → 丢弃。 */
    @PostMapping("/candidates/{id}/approve")
    public ApiResponse<String> approveCandidate(@PathVariable long id) {
        List<Map<String, Object>> candidates = evalRepository.listCandidates("NEW");
        Map<String, Object> c = candidates.stream()
                .filter(x -> ((Number) x.get("id")).longValue() == id)
                .findFirst().orElse(null);
        if (c == null) {
            return ApiResponse.error(404, "candidate not found: " + id);
        }
        long caseId = evalRepository.insertCase(
                "candidate-" + c.get("sessionId") + "-" + c.get("nodeName"),
                "RAM_IMPACT", str(c.get("kind")), str(c.get("title")),
                evalService.projectPathOf(((Number) c.get("sessionId")).longValue()),
                str(c.get("goldenJson")),
                ((Number) c.get("sessionId")).longValue(),
                System.currentTimeMillis() / 1000L);
        evalRepository.updateCandidateStatus(id, "APPROVED");
        return ApiResponse.success("case-" + caseId);
    }

    @PostMapping("/candidates/{id}/reject")
    public ApiResponse<String> rejectCandidate(@PathVariable long id) {
        evalRepository.updateCandidateStatus(id, "REJECTED");
        return ApiResponse.success("rejected");
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
