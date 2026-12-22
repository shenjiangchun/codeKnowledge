package com.huawei.hisi.ssh;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.huawei.hisi.piagent.PiAgentProperties;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.jce.SHA256;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SSH 工具后端（2026-12-22，Piora 内核借鉴 F6）：按每实例的主机清单连接远程主机执行命令、读写文件。
 *
 * <p>主机清单：{@code ~/.hisi-devtool/ssh.json}（可配），形如
 * {@code {"hosts":[{"name":"ci","host":"10.0.0.2","port":22,"user":"dev","password":"…","keyFile":"…"}]}}。
 * 口令/密钥文件路径只出现在这个本机文件里，绝不出现在工具参数与日志。清单文件权限 600（尽力而为），
 * 内容里有凭据，不要提交进 git（Piora 用系统凭据库，这里是每实例文件的简化版，如实说明）。
 *
 * <p>主机指纹 TOFU：首次连接记下 SHA-256 指纹放行，之后指纹变了拒绝（防中间人）。
 *
 * <p>JSch 由 org.eclipse.jgit.ssh.jsch 传递依赖提供（com.github.mwiede:jsch，包名 com.jcraft.jsch）。
 */
@Slf4j
@Component
public class SshToolService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final PiAgentProperties properties;

    public SshToolService(PiAgentProperties properties) {
        this.properties = properties;
    }

    public record Host(String name, String host, int port, String user, String password, String keyFile) {
    }

    public record RunResult(int exitCode, String stdout, String stderr) {
    }

    /** 工具用的默认时限（秒）。 */
    public int defaultTimeoutSeconds() {
        PiAgentProperties.Ssh cfg = properties.getSsh();
        return cfg == null || cfg.getTimeoutSeconds() <= 0 ? 30 : cfg.getTimeoutSeconds();
    }

    /** 主机清单；文件缺失/解析失败时为空（工具侧报「没有配置 SSH 主机」）。 */
    public List<Host> hosts() {
        try {
            Path file = configFile();
            if (!Files.isRegularFile(file)) {
                return List.of();
            }
            Map<?, ?> root = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            Object raw = root.get("hosts");
            if (!(raw instanceof List<?> list)) {
                return List.of();
            }
            return list.stream().filter(Map.class::isInstance).map(Map.class::cast).map(h -> new Host(
                    str(h.get("name")), str(h.get("host")),
                    h.get("port") instanceof Number n ? n.intValue() : 22,
                    str(h.get("user")), str(h.get("password")), str(h.get("keyFile")))).toList();
        } catch (Exception e) {
            log.warn("[Ssh] 主机清单读取失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 执行一条命令。主机不存在返回 null（工具侧报错）。 */
    public RunResult exec(String name, String command, int timeoutSeconds) {
        Host host = hostOf(name);
        if (host == null) {
            return null;
        }
        try {
            Session session = connect(host, timeoutSeconds);
            try {
                ChannelExec channel = (ChannelExec) session.openChannel("exec");
                channel.setCommand(command);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                channel.setOutputStream(out);
                channel.setErrStream(err);
                channel.connect(Math.max(1, timeoutSeconds) * 1000);
                long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
                while (!channel.isClosed() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(200);
                }
                int exit = channel.getExitStatus();
                channel.disconnect();
                return new RunResult(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
            } finally {
                session.disconnect();
            }
        } catch (Exception e) {
            log.warn("[Ssh] exec 失败 host={}: {}", name, e.getMessage());
            return new RunResult(-1, "", String.valueOf(e.getMessage()));
        }
    }

    /** 读远程文本文件。 */
    public String read(String name, String remotePath, int timeoutSeconds) {
        Host host = hostOf(name);
        if (host == null) {
            return null;
        }
        return sftp(host, timeoutSeconds, channel -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            channel.get(remotePath, out);
            return out.toString(StandardCharsets.UTF_8);
        });
    }

    /** 写远程文本文件（覆盖）。 */
    public boolean write(String name, String remotePath, String content, int timeoutSeconds) {
        Host host = hostOf(name);
        if (host == null) {
            return false;
        }
        Boolean done = sftp(host, timeoutSeconds, channel -> {
            channel.put(new java.io.ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), remotePath,
                    ChannelSftp.OVERWRITE);
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    private <T> T sftp(Host host, int timeoutSeconds, SftpOp<T> op) {
        try {
            Session session = connect(host, timeoutSeconds);
            try {
                ChannelSftp channel = (ChannelSftp) session.openChannel("sftp");
                channel.connect(Math.max(1, timeoutSeconds) * 1000);
                try {
                    return op.apply(channel);
                } finally {
                    channel.disconnect();
                }
            } finally {
                session.disconnect();
            }
        } catch (Exception e) {
            log.warn("[Ssh] sftp 失败 host={}: {}", host.name(), e.getMessage());
            return null;
        }
    }

    @FunctionalInterface
    private interface SftpOp<T> {
        T apply(ChannelSftp channel) throws Exception;
    }

    /** 连接并做 TOFU 指纹校验。 */
    Session connect(Host host, int timeoutSeconds) throws Exception {
        JSch jsch = new JSch();
        jsch.setHostKeyRepository(new TofuRepository(host));
        if (host.keyFile() != null && !host.keyFile().isBlank()) {
            jsch.addIdentity(host.keyFile());
        }
        Session session = jsch.getSession(host.user(), host.host(), host.port());
        if (host.password() != null && !host.password().isBlank()) {
            session.setPassword(host.password());
        }
        session.setConfig("StrictHostKeyChecking", "yes");
        session.setTimeout(Math.max(1, timeoutSeconds) * 1000);
        session.connect(Math.max(1, timeoutSeconds) * 1000);
        return session;
    }

    /** TOFU 指纹库：首次记下放行，之后不一致拒绝；库文件 ~/.hisi-devtool/ssh-known-hosts.json。 */
    private final class TofuRepository implements HostKeyRepository {
        private final Host host;

        TofuRepository(Host host) {
            this.host = host;
        }

        @Override
        public int check(String hostName, byte[] key) {
            try {
                String fingerprint = sha256(key);
                Map<String, String> store = load();
                String known = store.get(host.name());
                if (known == null) {
                    store.put(host.name(), fingerprint);
                    save(store);
                    log.info("[Ssh] 首次连接 {}，记下指纹 {}", host.name(), fingerprint);
                    return OK;
                }
                return known.equals(fingerprint) ? OK : CHANGED;
            } catch (Exception e) {
                return NOT_INCLUDED;
            }
        }

        @Override
        public void add(HostKey hostKey, com.jcraft.jsch.UserInfo ui) {
        }

        @Override
        public void remove(String host, String type) {
        }

        @Override
        public void remove(String host, String type, byte[] key) {
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "hisi-tofu";
        }

        @Override
        public HostKey[] getHostKey() {
            return new HostKey[0];
        }

        @Override
        public HostKey[] getHostKey(String host, String type) {
            return new HostKey[0];
        }

        private Map<String, String> load() throws Exception {
            Path file = knownHostsFile();
            if (!Files.isRegularFile(file)) {
                return new LinkedHashMap<>();
            }
            Map<?, ?> raw = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), Map.class);
            Map<String, String> out = new LinkedHashMap<>();
            raw.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
            return out;
        }

        private void save(Map<String, String> store) throws Exception {
            Path file = knownHostsFile();
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAPPER.writeValueAsString(store), StandardCharsets.UTF_8);
        }
    }

    private static String sha256(byte[] key) throws Exception {
        SHA256 hash = new SHA256();
        hash.init();
        hash.update(key, 0, key.length);
        StringBuilder sb = new StringBuilder();
        for (byte b : hash.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private Host hostOf(String name) {
        return hosts().stream().filter(h -> h.name() != null && h.name().equals(name)).findFirst().orElse(null);
    }

    private Path configFile() {
        String configured = properties.getSsh() == null ? "" : properties.getSsh().getConfigFile();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        return Path.of(System.getProperty("user.home", "."), ".hisi-devtool", "ssh.json");
    }

    private Path knownHostsFile() {
        return Path.of(System.getProperty("user.home", "."), ".hisi-devtool", "ssh-known-hosts.json");
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
