package com.huawei.hisi.mcp;

import com.huawei.hisi.ssh.SshToolService;
import io.modelcontextprotocol.spec.McpSchema;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * SSH MCP 工具（2026-12-22，Piora 内核借鉴 F6）：智能体操作主机清单里的远程主机（执行命令、读写文件）。
 * 主机名来自平台配置的清单（~/.hisi-devtool/ssh.json），凭据不出现在工具参数里；主机指纹 TOFU。
 * 只给开发流（workbench-dev）——修复任务里部署/验证远程环境用。
 */
@Component
public class SshMcpTools {

    private final SshToolService ssh;

    public SshMcpTools(SshToolService ssh) {
        this.ssh = ssh;
    }

    private int timeout() {
        return ssh.defaultTimeoutSeconds();
    }

    @McpTool(name = "ssh_exec",
            description = "在配置的远程主机上执行一条命令，返回退出码与 stdout/stderr。主机名来自平台的主机清单；"
                    + "没有配置主机/连不上会得到明确错误。超时按平台配置（默认 30 秒）。")
    public McpSchema.CallToolResult exec(@McpToolParam(description = "主机清单里的主机名") String host,
                                         @McpToolParam(description = "要执行的命令") String command) {
        SshToolService.RunResult result = ssh.exec(host, command, timeout());
        if (result == null) {
            return McpToolSupport.error("ssh_exec", "没有这个 SSH 主机：" + host + "（先让管理员在主机清单里配置）");
        }
        if (result.exitCode() != 0) {
            return McpToolSupport.error("ssh_exec",
                    "exit=" + result.exitCode() + "\n" + result.stdout() + result.stderr());
        }
        return McpToolSupport.ok(Map.of("exitCode", result.exitCode(), "stdout", result.stdout(), "stderr", result.stderr()));
    }

    @McpTool(name = "ssh_read",
            description = "读远程主机上的一个文本文件。")
    public McpSchema.CallToolResult read(@McpToolParam(description = "主机名") String host,
                                         @McpToolParam(description = "远程文件路径") String path) {
        String content = ssh.read(host, path, timeout());
        if (content == null) {
            return McpToolSupport.error("ssh_read", "读取失败：主机不存在或传输出错（见后端日志）");
        }
        return McpToolSupport.ok(content);
    }

    @McpTool(name = "ssh_write",
            description = "把文本写到远程主机的文件（覆盖）。路径要写全（绝对路径），不要覆盖系统文件。")
    public McpSchema.CallToolResult write(@McpToolParam(description = "主机名") String host,
                                          @McpToolParam(description = "远程文件路径（绝对路径）") String path,
                                          @McpToolParam(description = "文件内容") String content) {
        boolean ok = ssh.write(host, path, content, timeout());
        return ok ? McpToolSupport.ok(Map.of("written", true))
                : McpToolSupport.error("ssh_write", "写入失败：主机不存在或传输出错（见后端日志）");
    }
}
