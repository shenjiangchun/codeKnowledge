package com.huawei.hisi.archdiagnosis.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 框架入口的判定：类上 / 方法上的回调注解、启动入口；源码文本口径与语法树口径对同一份代码要给出同一个结论。
 */
@DisplayName("架构诊断：框架入口判定")
class FrameworkEntriesTest {

    @Test
    @DisplayName("源码文本口径：启动入口、类上注解、方法上注解、带包名的注解、各类 Listener 都能认出来")
    void textReasons() {
        assertThat(FrameworkEntries.reasonOfSource(
                "class App { public static void main(String[] args) {} }")).isEqualTo("main 方法");
        assertThat(FrameworkEntries.reasonOfSource("@Configuration public class C {}")).isEqualTo("标了 @Configuration");
        assertThat(FrameworkEntries.reasonOfSource("public class J { @Scheduled(fixedDelay = 1000) void tick() {} }"))
                .isEqualTo("标了 @Scheduled");
        assertThat(FrameworkEntries.reasonOfSource("@org.springframework.stereotype.Controller public class C {}"))
                .isEqualTo("标了 @Controller");
        assertThat(FrameworkEntries.reasonOfSource("@KafkaListener(topics = \"t\") public class L {}"))
                .isEqualTo("标了 @KafkaListener");
        assertThat(FrameworkEntries.reasonOfSource("@MyOwnListener public class L {}")).isEqualTo("标了 @MyOwnListener");
    }

    @Test
    @DisplayName("源码文本口径：普通注解、普通类、注释里只有 @Override 的都不算；空内容不算")
    void textNonEntries() {
        assertThat(FrameworkEntries.reasonOfSource(
                "@Service @Transactional public class S { @Override public String toString() { return \"s\"; } }"))
                .isNull();
        assertThat(FrameworkEntries.reasonOfSource("public class Plain { int f() { int main = 1; return main; } }")).isNull();
        assertThat(FrameworkEntries.reasonOfSource(null)).isNull();
        assertThat(FrameworkEntries.reasonOfSource("   ")).isNull();
    }

    @Test
    @DisplayName("语法树口径：与文本口径同一个结论")
    void astMatchesText() {
        assertThat(reasonOfAst("package a; @SpringBootApplication public class App {"
                + " public static void main(String[] args) {} }")).isEqualTo("main 方法");
        assertThat(reasonOfAst("package a; @Aspect public class A {}")).isEqualTo("类上标了 @Aspect");
        assertThat(reasonOfAst("package a; public class P { @PostConstruct void init() {} }"))
                .isEqualTo("方法上标了 @PostConstruct");
        assertThat(reasonOfAst("package a; public class Plain { public int f() { return 1; } }")).isNull();
    }

    private static String reasonOfAst(String source) {
        com.github.javaparser.ParseResult<com.github.javaparser.ast.CompilationUnit> parsed =
                new com.github.javaparser.JavaParser().parse(source);
        assertThat(parsed.isSuccessful()).as("夹具源码要能解析").isTrue();
        return FrameworkEntries.reasonOf(parsed.getResult().orElseThrow().getType(0));
    }
}
