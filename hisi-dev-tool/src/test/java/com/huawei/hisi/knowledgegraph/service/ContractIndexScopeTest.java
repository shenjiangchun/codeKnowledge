package com.huawei.hisi.knowledgegraph.service;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 跨轮类声明注册表作用域（2026-12-30 L1 内存泄漏修复）：
 * GLOBAL_DECLARATIONS / GLOBAL_UNITS 曾经只增不减——53 仓 × 每晚一轮 × 全项目类声明（整棵 AST）
 * 永久驻留，是「多次触发 → 内存溢出」的主因。现在改为每轮建图作用域：beginBuildScope()（clearGlobal）
 * 清空，本轮重新登记；下一轮清空后只剩本轮条目，不再累积。
 */
@DisplayName("契约索引：跨轮类声明注册表不累积")
class ContractIndexScopeTest {

    @AfterEach
    void cleanup() {
        RpcContractScanner.ContractIndex.clearGlobal();
    }

    @Test
    @DisplayName("collectContracts 登记本轮类声明；clearGlobal 后清空")
    void collectRegistersAndClearEmpties() {
        RpcContractScanner scanner = new RpcContractScanner();
        RpcContractScanner.ContractIndex index = new RpcContractScanner.ContractIndex();
        CompilationUnit unit = StaticJavaParser.parse(
                "package com.demo.a; public class Alpha { public static final String P = \"/a\"; }");

        scanner.collectContracts(unit, "/proj/a", "Alpha.java", index);
        assertTrue(RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey("com.demo.a.Alpha"),
                "本轮登记应进入全局注册表");

        RpcContractScanner.ContractIndex.clearGlobal();
        assertTrue(RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.isEmpty(), "clearGlobal 后应为空");
        assertTrue(RpcContractScanner.ContractIndex.GLOBAL_UNITS.isEmpty(), "clearGlobal 后 UNITS 应为空");
    }

    @Test
    @DisplayName("两轮建图不累积：第二轮开始清空后只含本轮登记的类")
    void twoRoundsDoNotAccumulate() {
        RpcContractScanner scanner = new RpcContractScanner();

        // 第一轮：项目 A 的类登记
        RpcContractScanner.ContractIndex.clearGlobal();
        CompilationUnit a = StaticJavaParser.parse(
                "package com.demo.a; public class Alpha { public static final String P = \"/a\"; }");
        scanner.collectContracts(a, "/proj/a", "Alpha.java", new RpcContractScanner.ContractIndex());
        assertTrue(RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey("com.demo.a.Alpha"));

        // 第二轮：beginBuildScope（clearGlobal）后只登记项目 B 的类
        RpcContractScanner.ContractIndex.clearGlobal();
        CompilationUnit b = StaticJavaParser.parse(
                "package com.demo.b; public class Beta { public static final String Q = \"/b\"; }");
        scanner.collectContracts(b, "/proj/b", "Beta.java", new RpcContractScanner.ContractIndex());

        assertEquals(1, RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.size(),
                "第二轮后不应残留第一轮的类声明（跨轮累积=内存泄漏）");
        assertTrue(RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey("com.demo.b.Beta"));
        assertTrue(!RpcContractScanner.ContractIndex.GLOBAL_DECLARATIONS.containsKey("com.demo.a.Alpha"));
        assertEquals(1, RpcContractScanner.ContractIndex.GLOBAL_UNITS.size());
    }

    @Test
    @DisplayName("clearPerBuildCaches 清空外部声明 miss 缓存（跨轮缓存 miss 会让下轮永远查不到）")
    void clearPerBuildCachesResetsMisses() throws Exception {
        RpcContractScanner scanner = new RpcContractScanner();
        // 没有绑定外部定位器：任何查找都算 miss 并记录
        java.lang.reflect.Field f = RpcContractScanner.class.getDeclaredField("externalLookupMisses");
        f.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Set<String> misses = (java.util.Set<String>) f.get(scanner);
        misses.add("com.demo.Missing");
        scanner.clearPerBuildCaches();
        assertTrue(misses.isEmpty(), "每轮开始应清掉上一轮的 miss 记录");
    }
}
