package com.huawei.hisi.archdiagnosis.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 拿本项目（HiSi 自己）的源码跑一遍源码扫描：2026-12-14 真机实测时人工数出「42 个控制器里 25 个直接持有仓库或驱动、
 * 最大的类 4250 行」，而当时的报告一条都没有。这里不断言具体数字（源码一直在变），只断言这几类问题都查得出来、
 * 并且在一台内存紧张的机器上也跑得完；具体的数字打印出来供人工核对。
 *
 * <p>只有在项目自己的目录里跑才生效（导出的临时副本也是同一份源码）；别的项目里跳过。</p>
 */
@DisplayName("架构诊断：源码扫描跑在本项目自己的源码上")
class SourceArchitectureScannerRealProjectTest {

    @Test
    @DisplayName("HiSi 自己：控制器直接依赖仓库 / 驱动查得出来、4250 行的类查得出来、包级循环查得出来")
    void scansThisProjectItself() {
        Path module = Paths.get(System.getProperty("user.dir")).normalize();
        assumeTrue(Files.isDirectory(module.resolve("src/main/java/com/huawei/hisi")), "不在本项目里跑，跳过");

        long start = System.nanoTime();
        SourceArchitectureScanner.Result result = SourceArchitectureScanner.scan(List.of(module.toString()));
        long millis = (System.nanoTime() - start) / 1_000_000;

        System.out.println("[SourceArch][real] files=" + result.scannedFiles() + " parseFailures=" + result.parseFailures()
                + " kotlinSkipped=" + result.kotlinFilesSkipped() + " classes=" + result.classes().size()
                + " controllers=" + result.controllerCount() + " violating=" + result.violatingControllerCount()
                + " violations=" + result.violationsByKind()
                + " oversized=" + result.oversizedClasses().size()
                + " packageCycles=" + result.packageCycles().size() + " classCycles=" + result.classCycles().size()
                + " ms=" + millis);
        for (SourceArchitectureScanner.OversizedClass c : result.oversizedClasses()) {
            System.out.println("[SourceArch][real] oversized " + c.className() + " lines=" + c.lines() + " methods=" + c.methodCount());
        }
        int shown = 0;
        for (SourceArchitectureScanner.LayerViolation v : result.layerViolations()) {
            if (shown++ >= 40) {
                break;
            }
            System.out.println("[SourceArch][real] layer " + v.className() + " -> " + v.dependsOn() + " [" + v.kind() + " " + v.via() + " " + v.member() + "]");
        }
        List<SourceArchitectureScanner.Cycle> cycles = result.packageCycles();
        for (int i = 0; i < Math.min(5, cycles.size()); i++) {
            List<String> members = cycles.get(i).members();
            System.out.println("[SourceArch][real] packageCycle size=" + members.size() + " edges=" + cycles.get(i).edgeCount()
                    + " " + members.subList(0, Math.min(6, members.size())));
        }

        assertThat(result.applicable()).isTrue();
        // 绝大多数文件都解析得出来；个别语法太新的允许失败，但要少到不碍事
        assertThat(result.parseFailures() * 100).isLessThan(result.scannedFiles());
        // 三类都查得出来
        assertThat(result.violatingControllerCount()).isGreaterThanOrEqualTo(15);
        assertThat(result.oversizedClasses()).anyMatch(c -> c.className().endsWith(".KnowledgeGraphController") && c.lines() >= 4000);
        assertThat(result.packageCycles()).isNotEmpty();
        assertThat(millis).isLessThan(120_000L);
    }
}
