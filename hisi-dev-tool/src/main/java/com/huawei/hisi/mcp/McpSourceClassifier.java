package com.huawei.hisi.mcp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@code /mcp} 来源分流的三态判定（v6.0 team-platform 2.2，design §4.3）：回环 = 全量面，内网 = 只读面，其余拒绝。
 *
 * <p>纯函数、不做名字解析（来源地址与配置段都按字面解析，解析不了的一律拒绝）。
 * 反向代理会把自己的地址当成对端地址，所以对端在「可信代理」段内时，改按 {@code X-Forwarded-For}
 * 里最后一个地址判定来源（追加式反代把它接在最后，覆盖式反代只留它）；对端不可信时转发头一律忽略，
 * 内网机器伪造 {@code X-Forwarded-For: 127.0.0.1} 拿不到全量面。</p>
 */
public final class McpSourceClassifier {

    public enum Face {
        FULL, READ_ONLY, REJECTED
    }

    /** face = 客户端实际被分到的面；clientAddress = 判定所用的来源地址（经可信代理时是转发头里的客户端地址）。 */
    public record Verdict(Face face, String clientAddress) {
    }

    private final List<Cidr> intranet;
    private final List<Cidr> trustedProxies;

    /** 配置段写错直接抛异常：分流规则配错不该带着病启动。 */
    public McpSourceClassifier(List<String> intranetCidrs, List<String> trustedProxyCidrs) {
        this.intranet = Cidr.parseAll(intranetCidrs, "intranet-cidrs");
        this.trustedProxies = Cidr.parseAll(trustedProxyCidrs, "trust-proxies");
    }

    public Verdict classify(String peerAddress, String forwardedFor) {
        byte[] peer = toBytes(peerAddress);
        if (peer == null) {
            return new Verdict(Face.REJECTED, String.valueOf(peerAddress));
        }
        // 先解代理再看来源：同机反代的对端地址就是回环，必须先换成转发头里的客户端地址再判回环
        byte[] client = peer;
        String clientText = peerAddress;
        if (Cidr.matchesAny(trustedProxies, peer)) {
            String last = lastForwarded(forwardedFor);
            if (last != null) {
                byte[] forwarded = toBytes(last);
                if (forwarded == null) {
                    // 可信代理给了读不懂的转发头：不猜，拒绝
                    return new Verdict(Face.REJECTED, last);
                }
                client = forwarded;
                clientText = last;
            }
        }
        if (isLoopback(client)) {
            return new Verdict(Face.FULL, clientText);
        }
        if (Cidr.matchesAny(intranet, client)) {
            return new Verdict(Face.READ_ONLY, clientText);
        }
        return new Verdict(Face.REJECTED, clientText);
    }

    /** IPv4 回环（127/8，含 IPv4-mapped 写法）或 IPv6 ::1。 */
    static boolean isLoopback(byte[] address) {
        if (isIpv4Mapped(address)) {
            return (address[12] & 0xFF) == 127;
        }
        for (int i = 0; i < 15; i++) {
            if (address[i] != 0) {
                return false;
            }
        }
        return address[15] == 1;
    }

    static boolean isIpv4Mapped(byte[] address) {
        for (int i = 0; i < 10; i++) {
            if (address[i] != 0) {
                return false;
            }
        }
        return address[10] == (byte) 0xFF && address[11] == (byte) 0xFF;
    }

    /** 取转发头里最后一个地址（追加式反代把真实客户端接在最后）；兼容 {@code [v6]:port} 与 {@code v4:port}。 */
    static String lastForwarded(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String[] entries = header.split(",");
        for (int i = entries.length - 1; i >= 0; i--) {
            String entry = entries[i].trim();
            if (entry.isEmpty()) {
                continue;
            }
            if (entry.startsWith("[")) {
                int end = entry.indexOf(']');
                return end > 0 ? entry.substring(1, end) : null;
            }
            int colons = 0;
            for (int c = 0; c < entry.length(); c++) {
                if (entry.charAt(c) == ':') {
                    colons++;
                }
            }
            return colons == 1 ? entry.substring(0, entry.indexOf(':')) : entry;
        }
        return null;
    }

    /** 地址 → 16 字节（IPv4 转 IPv4-mapped IPv6）；格式不对返回 null。不查 DNS。 */
    static byte[] toBytes(String text) {
        if (text == null) {
            return null;
        }
        String s = text.trim();
        int zone = s.indexOf('%');
        if (zone >= 0) {
            s = s.substring(0, zone);
        }
        if (s.length() > 2 && s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        if (s.indexOf(':') < 0) {
            Long v4 = ipv4AsLong(s);
            return v4 == null ? null : ipv4Mapped(v4);
        }
        if (s.indexOf('.') >= 0) {
            // 末段是内嵌 IPv4（如 ::ffff:10.0.0.1）：换成它对应的两个 16 位组，之后按纯 IPv6 解析
            int lastColon = s.lastIndexOf(':');
            if (lastColon < 0) {
                return null;
            }
            Long tail = ipv4AsLong(s.substring(lastColon + 1));
            if (tail == null) {
                return null;
            }
            s = s.substring(0, lastColon + 1) + String.format("%x:%x", tail >>> 16, tail & 0xFFFF);
        }
        int compression = s.indexOf("::");
        if (compression >= 0 && s.indexOf("::", compression + 1) >= 0) {
            return null;
        }
        String leftText = compression >= 0 ? s.substring(0, compression) : s;
        String rightText = compression >= 0 ? s.substring(compression + 2) : "";
        int[] left = groups(leftText);
        int[] right = groups(rightText);
        if (left == null || right == null) {
            return null;
        }
        int given = left.length + right.length;
        if (compression >= 0 ? given > 7 : given != 8) {
            return null;
        }
        int[] groups = new int[8];
        System.arraycopy(left, 0, groups, 0, left.length);
        System.arraycopy(right, 0, groups, 8 - right.length, right.length);
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = (byte) (groups[i] >>> 8);
            out[i * 2 + 1] = (byte) groups[i];
        }
        return out;
    }

    /** 点分 IPv4 → 无符号 32 位；格式不对返回 null。 */
    private static Long ipv4AsLong(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        long value = 0;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3 || !digitsOnly(part)) {
                return null;
            }
            int octet = Integer.parseInt(part);
            if (octet > 255) {
                return null;
            }
            value = (value << 8) | octet;
        }
        return value;
    }

    private static byte[] ipv4Mapped(long v4) {
        byte[] out = new byte[16];
        out[10] = (byte) 0xFF;
        out[11] = (byte) 0xFF;
        for (int i = 0; i < 4; i++) {
            out[12 + i] = (byte) (v4 >>> (24 - 8 * i));
        }
        return out;
    }

    /** 冒号分隔的 16 位组（可为空串）；有一段不合法返回 null。 */
    private static int[] groups(String text) {
        if (text.isEmpty()) {
            return new int[0];
        }
        String[] pieces = text.split(":", -1);
        if (pieces.length > 8) {
            return null;
        }
        int[] out = new int[pieces.length];
        for (int i = 0; i < pieces.length; i++) {
            String piece = pieces[i];
            if (piece.isEmpty() || piece.length() > 4) {
                return null;
            }
            for (int c = 0; c < piece.length(); c++) {
                if (Character.digit(piece.charAt(c), 16) < 0) {
                    return null;
                }
            }
            out[i] = Integer.parseInt(piece, 16);
        }
        return out;
    }

    private static boolean digitsOnly(String s) {
        for (int c = 0; c < s.length(); c++) {
            if (!Character.isDigit(s.charAt(c))) {
                return false;
            }
        }
        return true;
    }

    /** 一个 CIDR 网段；IPv4 段按 IPv4-mapped 形式比较，前缀长度相应加上 96。 */
    record Cidr(byte[] network, int prefixBits) {

        /** 接受 {@code 地址/前缀}；不带前缀的单个地址按 /32（IPv4）或 /128（IPv6）处理。 */
        static Cidr parse(String text, String setting) {
            String s = text == null ? "" : text.trim();
            String problem = "hisi.mcp." + setting + " 不是合法 CIDR: " + text;
            int slash = s.lastIndexOf('/');
            byte[] network = toBytes(slash < 0 ? s : s.substring(0, slash));
            if (network == null) {
                throw new IllegalArgumentException(problem);
            }
            boolean ipv4 = isIpv4Mapped(network);
            int max = ipv4 ? 32 : 128;
            int prefix = max;
            if (slash >= 0) {
                String bits = s.substring(slash + 1);
                if (bits.isEmpty() || bits.length() > 3 || !digitsOnly(bits) || Integer.parseInt(bits) > max) {
                    throw new IllegalArgumentException(problem);
                }
                prefix = Integer.parseInt(bits);
            }
            return new Cidr(network, ipv4 ? 96 + prefix : prefix);
        }

        static List<Cidr> parseAll(List<String> cidrs, String setting) {
            List<Cidr> out = new ArrayList<>();
            for (String cidr : cidrs == null ? List.<String>of() : cidrs) {
                if (cidr != null && !cidr.isBlank()) {
                    out.add(Cidr.parse(cidr, setting));
                }
            }
            return List.copyOf(out);
        }

        static boolean matchesAny(List<Cidr> cidrs, byte[] address) {
            for (Cidr cidr : cidrs) {
                if (cidr.contains(address)) {
                    return true;
                }
            }
            return false;
        }

        boolean contains(byte[] address) {
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int rest = prefixBits % 8;
            if (rest == 0) {
                return true;
            }
            int mask = 0xFF << (8 - rest);
            return (address[fullBytes] & mask) == (network[fullBytes] & mask);
        }

        @Override
        public String toString() {
            return Arrays.toString(network) + "/" + prefixBits;
        }
    }
}
