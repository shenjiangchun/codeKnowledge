package com.huawei.hisi.ram.kg.dto;

/**
 * An entry / caller node (Controller, Scheduled, MQ listener, Feign client, ...).
 *
 * <p>{@code projectPath / serviceName / entryKey / httpMethod / urlPattern} 只有入口点查询会填
 * （方法节点作为调用方/被调方返回时为 null）。四参数构造保留给只关心「哪个类的哪个方法」的调用方。
 *
 * @param urlPattern HTTP 入口的路径模板（含 context-path，变量段归一成 {}）；非 HTTP 入口为 null
 */
public record Entry(String nodeId, String className, String methodName, String type,
                    String projectPath, String serviceName, String entryKey, String httpMethod, String urlPattern) {

    public Entry(String nodeId, String className, String methodName, String type) {
        this(nodeId, className, methodName, type, null, null, null, null, null);
    }
}
