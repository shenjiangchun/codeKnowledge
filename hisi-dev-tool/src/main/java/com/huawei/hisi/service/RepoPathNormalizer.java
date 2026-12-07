package com.huawei.hisi.service;

import java.util.ArrayList;
import java.util.List;

/**
 * 仓库相对路径归一化（v6.0 team-platform 2.1 路径翻译层，design §4.2）。
 * 只做字符串处理、不碰文件系统：反斜杠归一、压缩斜杠、剥 {@code .}/{@code ..}、拒绝绝对路径。
 * 中文、空格等非 ASCII / 空白字符原样保留（编码由 HTTP 层解码一次，这里不再解码）。
 */
public final class RepoPathNormalizer {

    /** 单个相对路径的长度上限。 */
    public static final int MAX_LENGTH = 2048;

    /** 拒绝原因。 */
    public enum Reject {
        BLANK, TOO_LONG, CONTROL_CHAR, ABSOLUTE, PARENT_SEGMENT, EMPTY
    }

    private RepoPathNormalizer() {
    }

    /** 是否绝对路径：以 {@code /} 或 {@code \} 开头（含 UNC），或 Windows 盘符开头（{@code C:/x}、{@code C:\x}、{@code C:x}）。 */
    public static boolean isAbsolute(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        char first = raw.charAt(0);
        if (first == '/' || first == '\\') {
            return true;
        }
        return raw.length() >= 2 && isAsciiLetter(first) && raw.charAt(1) == ':';
    }

    /** 是否含 {@code ..} 段（两种斜杠都算）。 */
    public static boolean hasParentSegment(String raw) {
        if (raw == null) {
            return false;
        }
        for (String segment : raw.replace('\\', '/').split("/", -1)) {
            if ("..".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 归一化。{@code ..} 在这里被剥掉（design §4.2「剥 ..」）：{@code a/../b} 归一为 {@code b}，
     * 越过仓库根的 {@code ..} 直接丢弃，结果永远落在仓库内。
     *
     * @throws InvalidRepoPathException 空白 / 过长 / 含控制字符 / 绝对路径 / 归一化后为空
     */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            throw reject(Reject.BLANK, raw);
        }
        if (raw.length() > MAX_LENGTH) {
            throw reject(Reject.TOO_LONG, raw);
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw reject(Reject.CONTROL_CHAR, raw);
            }
        }
        if (isAbsolute(raw)) {
            throw reject(Reject.ABSOLUTE, raw);
        }
        List<String> segments = new ArrayList<>();
        for (String segment : raw.replace('\\', '/').split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
                continue;
            }
            segments.add(segment);
        }
        if (segments.isEmpty()) {
            throw reject(Reject.EMPTY, raw);
        }
        return String.join("/", segments);
    }

    public static InvalidRepoPathException reject(Reject reason, String raw) {
        String shown = raw == null ? "" : "：" + abbreviate(raw);
        String message = switch (reason) {
            case BLANK -> "路径不能为空";
            case TOO_LONG -> "路径过长（上限 " + MAX_LENGTH + " 字符）" + shown;
            case CONTROL_CHAR -> "路径含控制字符" + shown;
            case ABSOLUTE -> "只接受仓库相对路径，不接受绝对路径" + shown;
            case PARENT_SEGMENT -> "路径不能含 .." + shown;
            case EMPTY -> "路径归一化后为空" + shown;
        };
        return new InvalidRepoPathException(reason, message);
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }

    private static String abbreviate(String raw) {
        return raw.length() <= 200 ? raw : raw.substring(0, 200) + "…";
    }

    /** 路径不合法（code 400）。 */
    public static final class InvalidRepoPathException extends PathTranslationException {

        private final Reject reason;

        private InvalidRepoPathException(Reject reason, String message) {
            super(400, message);
            this.reason = reason;
        }

        public Reject reason() {
            return reason;
        }
    }
}
