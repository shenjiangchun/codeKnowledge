/**
 * HiSi 工作区护栏的测试驱动（不在产品里用）：把护栏扩展加载进来，喂给它一串工具调用，把每次的结论打成 JSON。
 *
 * 用法：node hisi-workspace-guard.harness.mjs <护栏扩展（.mjs 副本）> <用例 JSON 文件> <结果输出文件>
 * 用例文件：[{ toolName, input, cwd }]；结果文件：[{ block, reason }]，顺序与用例一一对应。
 * 模式与平台路径从环境变量读（HISI_GUARD_MODE / HISI_PLATFORM_PATHS），和产品里 pi 进程拿到的一样。
 * 护栏扩展是 ESM 写法的 .js：Node 直接 import 时按所在目录的 package.json 判定模块类型，
 * 所以调用方先把它复制成 .mjs 再交给这里。
 */
import { readFileSync, writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

const [, , extensionPath, caseFile, outFile] = process.argv;
const cases = JSON.parse(readFileSync(caseFile, "utf8"));

const handlers = new Map();
const commands = new Map();
const pi = {
    on(name, handler) {
        handlers.set(name, handler);
    },
    registerCommand(name, options) {
        commands.set(name, options);
    },
};

// Windows 上 import 绝对路径必须是 file:// 地址
const factory = (await import(pathToFileURL(extensionPath).href)).default;
await factory(pi);

const toolCall = handlers.get("tool_call");
const toolResult = handlers.get("tool_result");
const results = [];
for (let i = 0; i < cases.length; i++) {
    const c = cases[i];
    const id = "t" + i;
    const result = await toolCall({ toolName: c.toolName, toolCallId: id, input: c.input }, { cwd: c.cwd, hasUI: false });
    if (toolResult && c.result) {
        // 结果阶段的用例：允许先把磁盘内容改成「写完之后」的样子，再喂 tool_result
        if (c.resultAfter !== undefined && c.pathOnDisk) {
            writeFileSync(c.pathOnDisk, c.resultAfter, "utf8");
        }
        await toolResult({ toolName: c.toolName, toolCallId: id, input: c.input, isError: c.result.err === 1 });
    }
    results.push({ block: Boolean(result?.block), reason: result?.reason ?? null });
}
writeFileSync(outFile, JSON.stringify({ commands: [...commands.keys()], results }), "utf8");
