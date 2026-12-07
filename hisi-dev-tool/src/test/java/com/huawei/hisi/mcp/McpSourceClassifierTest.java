package com.huawei.hisi.mcp;

import com.huawei.hisi.mcp.McpSourceClassifier.Face;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v6.0 2.2：/mcp 来源三态判定（回环=全量、内网=只读、其余拒绝）与可信代理转发头。 */
class McpSourceClassifierTest {

    private static final List<String> INTRANET = List.of("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "fc00::/7");
    private static final List<String> TRUSTED_PROXIES = List.of("127.0.0.0/8", "::1");
    private static final List<String> NONE = List.of();

    private final McpSourceClassifier classifier = new McpSourceClassifier(INTRANET, TRUSTED_PROXIES);

    private Face faceOf(String peer) {
        return classifier.classify(peer, null).face();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.1.2.3", "127.255.255.254", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1",
            "[::1]", "0000:0000:0000:0000:0000:0000:0000:0001"})
    void loopbackIsTheFullFace(String peer) {
        assertEquals(Face.FULL, faceOf(peer), peer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.254", "192.168.1.10",
            "fd12:3456::1", "fc00::1", "::ffff:10.0.0.1", "FD00::1"})
    void privateRangesAreTheReadOnlyFace(String peer) {
        assertEquals(Face.READ_ONLY, faceOf(peer), peer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"7.247.46.188", "203.0.113.5", "198.51.100.7", "8.8.8.8", "172.32.0.1", "172.15.255.255",
            "192.169.0.1", "9.255.255.255", "169.254.1.1", "0.0.0.0", "224.0.0.1", "fe80::1", "febf::1", "2001:db8::1",
            "::", "::ffff:8.8.8.8", "localhost", "example.com", "10.0.0.256", "10.0.0", "1.2.3.4.5", "1::2::3",
            "12345::", ":", "1:2:3:4:5:6:7:8:9"})
    void everythingElseIsRejectedWithoutNameResolution(String peer) {
        assertEquals(Face.REJECTED, faceOf(peer), peer);
    }

    @Test
    void emptyOrNullPeerIsRejected() {
        assertEquals(Face.REJECTED, faceOf(null));
        assertEquals(Face.REJECTED, faceOf(""));
        assertEquals(Face.REJECTED, faceOf("   "));
    }

    @Test
    void trustedProxyIsClassifiedByTheLastForwardedAddress() {
        assertEquals(new McpSourceClassifier.Verdict(Face.REJECTED, "203.0.113.5"),
                classifier.classify("127.0.0.1", "203.0.113.5"));
        assertEquals(new McpSourceClassifier.Verdict(Face.READ_ONLY, "10.1.2.3"),
                classifier.classify("127.0.0.1", "10.1.2.3"));
        assertEquals(new McpSourceClassifier.Verdict(Face.FULL, "127.0.0.1"),
                classifier.classify("127.0.0.1", "127.0.0.1"));
        // 追加式反代：客户端自己伪造的部分在前面，真实地址在最后
        assertEquals(Face.READ_ONLY, classifier.classify("127.0.0.1", "127.0.0.1, 198.51.100.7, 10.0.0.9").face());
        assertEquals(Face.REJECTED, classifier.classify("127.0.0.1", "10.0.0.1, 203.0.113.5").face());
        // 带端口 / 方括号的写法
        assertEquals(Face.REJECTED, classifier.classify("127.0.0.1", "203.0.113.5:8443").face());
        assertEquals(Face.READ_ONLY, classifier.classify("127.0.0.1", "[fd00::5]:443").face());
        assertEquals(Face.REJECTED, classifier.classify("::1", "2001:db8::9").face());
    }

    @Test
    void trustedProxyWithoutForwardedHeaderFallsBackToTheProxyAddress() {
        assertEquals(Face.FULL, classifier.classify("127.0.0.1", null).face());
        assertEquals(Face.FULL, classifier.classify("127.0.0.1", "").face());
        assertEquals(Face.FULL, classifier.classify("127.0.0.1", "   ").face());
    }

    @Test
    void forwardedHeaderIsIgnoredWhenThePeerIsNotATrustedProxy() {
        // 内网机器伪造「我是回环」：拿不到全量面
        assertEquals(new McpSourceClassifier.Verdict(Face.READ_ONLY, "10.2.3.4"),
                classifier.classify("10.2.3.4", "127.0.0.1"));
        // 公网机器伪造「我是内网」：照旧拒绝
        assertEquals(new McpSourceClassifier.Verdict(Face.REJECTED, "203.0.113.5"),
                classifier.classify("203.0.113.5", "10.0.0.1"));
    }

    @Test
    void unreadableForwardedHeaderFromATrustedProxyIsRejected() {
        assertEquals(Face.REJECTED, classifier.classify("127.0.0.1", "unknown").face());
        assertEquals(Face.REJECTED, classifier.classify("127.0.0.1", "<script>").face());
        assertEquals(Face.REJECTED, classifier.classify("127.0.0.1", "999.1.1.1").face());
        assertEquals(Face.READ_ONLY, classifier.classify("127.0.0.1", "10.0.0.1,").face(), "末尾的空白项跳过，取最后一个非空项");
        assertEquals(Face.FULL, classifier.classify("127.0.0.1", ",").face(), "全是空白项等于没有转发头");
    }

    @Test
    void intranetAndTrustedProxyRangesAreConfigurable() {
        // 公司内网用 7.x：没配就全拒（保守），配上就是只读面
        assertEquals(Face.REJECTED, faceOf("7.247.46.188"));
        McpSourceClassifier company = new McpSourceClassifier(List.of("7.0.0.0/8", "10.0.0.0/8"), NONE);
        assertEquals(Face.READ_ONLY, company.classify("7.247.46.188", "127.0.0.1").face(), "不信任任何代理时转发头一律忽略");
        assertEquals(Face.READ_ONLY, company.classify("10.0.0.1", null).face());
        assertEquals(Face.REJECTED, company.classify("203.0.113.5", "7.1.1.1").face());

        // compose 里的反代在 docker 网段：只信任这个段，别的内网机器伪造转发头无效
        McpSourceClassifier behindProxy = new McpSourceClassifier(INTRANET, List.of("172.18.0.0/16"));
        assertEquals(Face.REJECTED, behindProxy.classify("172.18.0.3", "203.0.113.5").face());
        assertEquals(Face.READ_ONLY, behindProxy.classify("172.18.0.3", "10.0.0.8").face());
        assertEquals(Face.FULL, behindProxy.classify("172.18.0.3", "127.0.0.1").face());
        assertEquals(Face.READ_ONLY, behindProxy.classify("172.19.0.3", "127.0.0.1").face(), "不在信任段：转发头被忽略");
    }

    @Test
    void misconfiguredRangesFailFast() {
        for (String bad : List.of("10.0.0.0/", "/8", "10.0.0.0/33", "abc/8", "fc00::/129", "10.0.0.0/x", "10.0.0.0/-1",
                "10.0.0.0/8/8", "10.0.0.256/8")) {
            assertThrows(IllegalArgumentException.class, () -> new McpSourceClassifier(List.of(bad), NONE), bad);
            assertThrows(IllegalArgumentException.class, () -> new McpSourceClassifier(NONE, List.of(bad)), bad);
        }
        // 空白项被忽略；两个空表 = 只放行回环
        McpSourceClassifier bare = new McpSourceClassifier(Arrays.asList(null, "", "  "), null);
        assertEquals(Face.FULL, bare.classify("127.0.0.1", null).face());
        assertEquals(Face.REJECTED, bare.classify("10.0.0.1", null).face());
    }

    @Test
    void aBareAddressIsAWholeHostRange() {
        McpSourceClassifier single = new McpSourceClassifier(List.of("10.1.2.3", "fd00::5"), NONE);
        assertEquals(Face.READ_ONLY, single.classify("10.1.2.3", null).face());
        assertEquals(Face.REJECTED, single.classify("10.1.2.4", null).face());
        assertEquals(Face.READ_ONLY, single.classify("fd00::5", null).face());
        assertEquals(Face.REJECTED, single.classify("fd00::6", null).face());

        McpSourceClassifier proxy = new McpSourceClassifier(INTRANET, List.of("::1", "127.0.0.1"));
        assertEquals(Face.REJECTED, proxy.classify("127.0.0.1", "203.0.113.5").face(), "不带前缀的单个地址也是可信代理，按转发头判");
        assertEquals(Face.FULL, proxy.classify("127.0.0.2", "203.0.113.5").face(), "127.0.0.2 不在信任名单：转发头被忽略，回环自己仍是全量面");
    }

    @Test
    void zoneIdAndBracketFormsAreParsed() {
        assertEquals(Face.REJECTED, faceOf("fe80::1%eth0"), "带 zone id 也能解析；链路本地不在内网段，照旧拒绝");
        assertEquals(Face.READ_ONLY, faceOf("fd00::1%20"));
        assertEquals(Face.FULL, faceOf("[0:0:0:0:0:0:0:1]"));
    }

    @Test
    void parserAgreesWithTheJdkForEveryForm() throws Exception {
        for (String literal : List.of("127.0.0.1", "10.1.2.3", "203.0.113.5", "255.255.255.255", "::", "::1", "2001:db8::1",
                "2001:db8:0:0:0:0:0:1", "fe80::ae28:ed0c:85b3:40b3", "fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
                "::ffff:10.0.0.1", "64:ff9b::1.2.3.4", "::ffff:0:10.0.0.1", "1:2:3:4:5:6:7:8")) {
            byte[] jdk = InetAddress.getByName(literal).getAddress();
            byte[] expected = new byte[16];
            if (jdk.length == 4) {
                expected[10] = (byte) 0xFF;
                expected[11] = (byte) 0xFF;
                System.arraycopy(jdk, 0, expected, 12, 4);
            } else {
                System.arraycopy(jdk, 0, expected, 0, 16);
            }
            assertArrayEquals(expected, McpSourceClassifier.toBytes(literal), literal);
        }
        // Java 把 IPv4-mapped 读成 4 字节；本项目统一成 16 字节，低 32 位应一致
        byte[] mapped = McpSourceClassifier.toBytes("::ffff:192.168.1.1");
        assertTrue(McpSourceClassifier.isIpv4Mapped(mapped));
        assertArrayEquals(InetAddress.getByName("192.168.1.1").getAddress(), Arrays.copyOfRange(mapped, 12, 16));
        assertFalse(McpSourceClassifier.isIpv4Mapped(McpSourceClassifier.toBytes("fd00::1")));
        assertFalse(McpSourceClassifier.isIpv4Mapped(McpSourceClassifier.toBytes("64:ff9b::1.2.3.4")), "普通 v6 里内嵌的 IPv4 不算 v4 地址");
    }

    @Test
    void cidrBoundariesAreExact() {
        McpSourceClassifier v4Only = new McpSourceClassifier(List.of("0.0.0.0/0"), NONE);
        assertEquals(Face.READ_ONLY, v4Only.classify("8.8.8.8", null).face());
        assertEquals(Face.REJECTED, v4Only.classify("fd00::1", null).face(), "v4 的 /0 不匹配 v6 地址");
        assertEquals(Face.READ_ONLY, v4Only.classify("::ffff:8.8.8.8", null).face(), "IPv4-mapped 写法就是 IPv4 地址");

        McpSourceClassifier one = new McpSourceClassifier(List.of("10.1.2.3/32", "fd00::1/128"), NONE);
        assertEquals(Face.READ_ONLY, one.classify("10.1.2.3", null).face());
        assertEquals(Face.REJECTED, one.classify("10.1.2.4", null).face());
        assertEquals(Face.READ_ONLY, one.classify("fd00::1", null).face());
        assertEquals(Face.REJECTED, one.classify("fd00::2", null).face());

        McpSourceClassifier linkLocal = new McpSourceClassifier(List.of("fe80::/10"), NONE);
        assertEquals(Face.READ_ONLY, linkLocal.classify("fe80::1", null).face());
        assertEquals(Face.READ_ONLY, linkLocal.classify("febf::1", null).face());
        assertEquals(Face.REJECTED, linkLocal.classify("fec0::1", null).face());

        McpSourceClassifier odd = new McpSourceClassifier(List.of("10.1.2.3/25", "192.168.1.0/23"), NONE);
        assertEquals(Face.READ_ONLY, odd.classify("10.1.2.127", null).face());
        assertEquals(Face.REJECTED, odd.classify("10.1.2.128", null).face());
        assertEquals(Face.READ_ONLY, odd.classify("192.168.0.200", null).face(), "/23 覆盖 192.168.0.0–192.168.1.255");
        assertEquals(Face.REJECTED, odd.classify("192.168.2.1", null).face());
    }

    @Test
    void lastForwardedEntryHandlesPortsBracketsAndBlanks() {
        assertEquals("10.0.0.1", McpSourceClassifier.lastForwarded("203.0.113.5, 10.0.0.1"));
        assertEquals("203.0.113.5", McpSourceClassifier.lastForwarded("203.0.113.5:8080"));
        assertEquals("2001:db8::1", McpSourceClassifier.lastForwarded("[2001:db8::1]:443"));
        assertEquals("fd00::1", McpSourceClassifier.lastForwarded("fd00::1"));
        assertEquals("10.0.0.2", McpSourceClassifier.lastForwarded("10.0.0.1, , 10.0.0.2, "));
        assertEquals(null, McpSourceClassifier.lastForwarded(null));
        assertEquals(null, McpSourceClassifier.lastForwarded(" , "));
    }
}
