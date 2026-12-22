package com.huawei.hisi.ssh;

import com.huawei.hisi.piagent.PiAgentProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SSH 工具后端：主机清单解析与缺主机的错误形态。不真连远程主机（本机没有 SSH 服务器——
 * 真实连接的验证留给有远程机的环境，如实说明）。
 */
@DisplayName("SshToolService resolves the host list and fails clearly when it is absent")
class SshToolServiceTest {

    @TempDir
    Path dir;

    private SshToolService service(String configFile) {
        PiAgentProperties properties = new PiAgentProperties();
        properties.getSsh().setConfigFile(configFile);
        return new SshToolService(properties);
    }

    @Test
    @DisplayName("主机清单：解析 name/host/port/user/password/keyFile；文件缺失时为空清单")
    void hostsAreParsedFromThePerInstanceFile() throws Exception {
        Path file = dir.resolve("ssh.json");
        Files.writeString(file, """
                {"hosts":[
                  {"name":"ci","host":"10.0.0.2","port":2222,"user":"dev","password":"p","keyFile":""},
                  {"name":"prod","host":"10.0.0.3","port":22,"user":"ops","keyFile":"C:/keys/id_ed25519"}
                ]}
                """);

        SshToolService service = service(file.toString());
        assertThat(service.hosts()).hasSize(2);
        SshToolService.Host ci = service.hosts().get(0);
        assertThat(ci.name()).isEqualTo("ci");
        assertThat(ci.port()).isEqualTo(2222);
        assertThat(service.hosts().get(1).keyFile()).contains("id_ed25519");

        SshToolService none = service(dir.resolve("missing.json").toString());
        assertThat(none.hosts()).isEmpty();
    }

    @Test
    @DisplayName("没有这个主机：exec/read/write 返回 null/false（工具侧转成明确错误）")
    void unknownHostFailsClearly() {
        SshToolService service = service(dir.resolve("missing.json").toString());

        assertThat(service.exec("ci", "ls", 5)).isNull();
        assertThat(service.read("ci", "/etc/hostname", 5)).isNull();
        assertThat(service.write("ci", "/tmp/x", "x", 5)).isFalse();
    }

    @Test
    @DisplayName("默认时限：配置为空时 30 秒")
    void defaultTimeoutIsThirtySeconds() {
        assertThat(service(dir.resolve("missing.json").toString()).defaultTimeoutSeconds()).isEqualTo(30);
    }
}
