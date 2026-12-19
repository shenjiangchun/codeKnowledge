package com.huawei.hisi.archdiagnosis.service;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 框架入口类的判定——诊断的幽灵类规则与修复流的代码实证共用这一份口径。
 *
 * <p>调用图里的「零入度」不等于没人用：启动类、配置类、切面、监听器、定时任务都由框架反射调用，
 * 图谱里永远看不到调用方。2026-12-19 真机：Spring Boot 启动类（只有 main，调的是框架库）被判成
 * 「幽灵类（isolated）」，自动修复流据此把启动类删了、还判了完成。所以判幽灵类之前先看它是不是框架入口。
 */
public final class FrameworkEntries {

    /** 标在类上就说明由框架创建并调用的注解（简单名；带包名的写法取最后一段）。 */
    static final Set<String> CLASS_ANNOTATIONS = Set.of(
            "SpringBootApplication", "SpringBootConfiguration", "EnableAutoConfiguration", "Configuration",
            "Controller", "RestController", "ControllerAdvice", "RestControllerAdvice", "Aspect",
            "WebFilter", "WebListener", "ServletComponent", "ServerEndpoint", "FeignClient");

    /** 标在方法上就说明由框架回调的注解（生命周期、调度、消息消费、Bean 装配）。 */
    static final Set<String> METHOD_ANNOTATIONS = Set.of(
            "PostConstruct", "PreDestroy", "Scheduled", "Schedules",
            "EventListener", "TransactionalEventListener",
            "Bean", "KafkaListener", "RabbitListener", "JmsListener", "StreamListener", "KafkaHandler",
            "RocketMQMessageListener");

    private static final Pattern MAIN_METHOD = Pattern.compile("\\bstatic\\s+void\\s+main\\s*\\(");
    private static final Pattern ANNOTATION = Pattern.compile("@\\s*([A-Za-z_][\\w]*(?:\\.[A-Za-z_][\\w]*)*)");

    private FrameworkEntries() {
    }

    /** 注解名（简单名或带包名）是不是「标在类上就由框架调用」的注解。 */
    public static boolean isClassAnnotation(String annotationName) {
        return CLASS_ANNOTATIONS.contains(lastSegment(annotationName));
    }

    /** 注解名（简单名或带包名）是不是「标在方法上就由框架回调」的注解；各类 Listener 按后缀算。 */
    public static boolean isMethodAnnotation(String annotationName) {
        String simple = lastSegment(annotationName);
        return METHOD_ANNOTATIONS.contains(simple) || simple.endsWith("Listener");
    }

    /**
     * 语法树口径：这个类型是不是框架入口。是的话返回原因（{@code main 方法} / {@code @Scheduled} …），否则 null。
     * 只看声明在这个类型上的方法和类上的注解；嵌套类各自单独判。
     */
    public static String reasonOf(TypeDeclaration<?> type) {
        for (MethodDeclaration method : type.getMethods()) {
            if ("main".equals(method.getNameAsString())) {
                return "main 方法";
            }
            for (AnnotationExpr annotation : method.getAnnotations()) {
                String name = annotation.getNameAsString();
                if (isMethodAnnotation(name) || isClassAnnotation(name)) {
                    return "方法上标了 @" + lastSegment(name);
                }
            }
        }
        for (AnnotationExpr annotation : type.getAnnotations()) {
            String name = annotation.getNameAsString();
            if (isClassAnnotation(name) || isMethodAnnotation(name)) {
                return "类上标了 @" + lastSegment(name);
            }
        }
        return null;
    }

    /**
     * 源码文本口径（只有一个文件的内容、不起语法树时用）：文件里有没有启动入口或框架回调注解。
     * 命中返回原因，没有返回 null。注释里提到的注解也会算——宁可少判一个幽灵类，不能把入口类当死代码。
     */
    public static String reasonOfSource(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        if (MAIN_METHOD.matcher(source).find()) {
            return "main 方法";
        }
        Matcher matcher = ANNOTATION.matcher(source);
        while (matcher.find()) {
            String simple = lastSegment(matcher.group(1));
            if (isClassAnnotation(simple) || isMethodAnnotation(simple)) {
                return "标了 @" + simple;
            }
        }
        return null;
    }

    private static String lastSegment(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1) : name;
    }
}
