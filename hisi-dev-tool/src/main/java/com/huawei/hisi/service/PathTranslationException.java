package com.huawei.hisi.service;

/**
 * 路径翻译层的业务拒绝：HTTP 200 + body code（与项目注册表等接口的口径一致）。
 */
public class PathTranslationException extends RuntimeException {

    private final int code;

    public PathTranslationException(int code, String message) {
        super(message);
        this.code = code;
    }

    public int code() {
        return code;
    }
}
