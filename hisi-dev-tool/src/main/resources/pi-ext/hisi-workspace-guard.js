/**
 * HiSi 工作区护栏 —— pi 扩展，由后端在启动每个带文件工具的 agent 流时用 --extension 显式加载。
 *
 * 智能体的文件类工具（read / write / edit / ls / find / grep）落在哪里、bash 命令指向哪里，在这里过一道：
 *   workspace 模式（写流：工作台开发、团队链开发）—— 工作目录是唯一许读写的范围，工作目录之外一律拒绝；
 *   deny 模式（只读分析流）—— 工作目录只是其中一个项目，不设范围，但不许碰平台自身的路径。
 * bash 两种模式都查：命令指向平台自身的路径时拒绝。
 * 例外只有技能目录（HISI_SKILL_PATHS）：智能体用技能时要用 read 读 SKILL.md 和它带的文件，所以两种模式下技能目录都对
 * 只读工具（read / ls / find / grep）开放；往里写、bash 里 cat 它，也算正常用法。
 *
 * 平台自身的路径（HISI_PLATFORM_PATHS，按 path.delimiter 分隔；多数是目录，程序包和 .env.local 是文件）里如果有工作目录
 * （工作台的 worktree 默认就建在 <用户目录>/.hisi-devtool/worktrees 下）或技能目录，不许碰的是它里面除「通到这两者的链」
 * 以外的每一枝，链上各级目录本身不算，工作目录 / 技能目录里面的东西是允许的。盘符根目录不算平台路径（后端传错了也挡掉）。
 *
 * 做不到的事，说在前面：bash 是一个 shell，先 cd 到别处再用相对路径（cd ~ && cat .hisi-devtool/secret.key）、
 * 用变量拼路径、用短文件名（PROGRA~1），这里的文本比对拦不住。文件类工具的限制是硬的，bash 这一条只兜常见情形
 * （绝对路径的各种写法、带 .. 的相对路径、以 . 开头的相对路径）。
 *
 * 另注册一个空命令 hisi-guard：后端启动 pi 后用 get_commands 核对它在不在，不在就说明这个扩展没加载上，拒绝往下跑
 * （pi 加载扩展失败时只记一条日志、照常运行）。
 */

import { createHash } from "node:crypto";
import { appendFileSync, existsSync, readFileSync, readdirSync, realpathSync, statSync } from "node:fs";
import { homedir } from "node:os";
import * as path from "node:path";
import { fileURLToPath } from "node:url";

const FILE_TOOLS = new Set(["read", "write", "edit", "ls", "find", "grep"]);
/** 只读的文件类工具：写流里工作目录之外，只有技能目录对它们开放。 */
const READ_FILE_TOOLS = new Set(["read", "ls", "find", "grep"]);
const UNICODE_SPACES = /[\u00A0\u2000-\u200A\u202F\u205F\u3000]/g;
const WIN = process.platform === "win32";

// ── 工具门禁（2026-12-22，Piora 内核借鉴 P1）──
// 审计：每一次工具调用（tool_call 钩子，执行前）都打一行结构化审计到 stderr，后端落库（agent_tool_audit）。
// 门禁：ask / review 模式下，写与执行类工具需要「本会话的批准文件」里有同工具同指纹的授权，否则 block——
// 被 block 的调用同样打审计行 + pending-approval 行（后端据此建审批单）。auto / full 只审计、不拦。
const permMode = process.env.HISI_TOOL_PERMISSION_MODE || "auto";
const auditSession = process.env.HISI_AUDIT_SESSION || "";
const approvalsPath = process.env.HISI_TOOL_APPROVALS || "";
const GATED_TOOLS = new Set(["write", "edit", "bash", "powershell"]);

/** 指纹 = sha256(tool + "\0" + args JSON)：批准只对同一工具同一参数的调用生效，参数一变授权即失效。 */
function fingerprint(tool, argsJson) {
    return createHash("sha256").update(tool + "\u0000" + argsJson).digest("hex");
}

/** 本会话的批准文件（后端在启动 pi 前写好）：{approved: [{tool, fingerprint}]}。读不到就当没有。 */
function readApprovals() {
    if (!approvalsPath) {
        return [];
    }
    try {
        const raw = JSON.parse(readFileSync(approvalsPath, "utf8"));
        return Array.isArray(raw?.approved) ? raw.approved : [];
    } catch {
        return [];
    }
}

// ── 文件改动捕获（2026-12-22，Piora 内核借鉴 P2）──
// write / edit 执行前把目标文件的旧内容读下来，结果回来后再读新内容，前后两份写进
// <HISI_SESSION_DIR>/file-changes.jsonl（后端跑完这个会话后导入 agent_file_change，修复流交付审查用）。
// 只捕文本且单个文件前后合计有上限：二进制与超大文件跳过，别把会话目录撑爆。
const changeSessionDir = process.env.HISI_SESSION_DIR || "";
const MAX_CAPTURE_BYTES = 200_000;
const pendingCaptures = new Map(); // toolCallId → { path, before }

function capturableFile(target) {
    try {
        const st = statSync(target);
        if (!st.isFile() || st.size > MAX_CAPTURE_BYTES) {
            return false;
        }
        // 二进制猜一下：带 NUL 的不捕
        const buf = readFileSync(target);
        return !buf.includes(0);
    } catch {
        return false;
    }
}

function captureBefore(toolCallId, target) {
    if (!changeSessionDir || !target) {
        return;
    }
    try {
        if (capturableFile(target)) {
            pendingCaptures.set(toolCallId, { path: target, before: readFileSync(target, "utf8") });
        } else {
            pendingCaptures.set(toolCallId, null);
        }
    } catch {
        // 读不到就当没有旧版本（新文件）
    }
}

function captureAfter(toolCallId, tool, argsJson) {
    if (!changeSessionDir) {
        return;
    }
    const pending = pendingCaptures.get(toolCallId);
    pendingCaptures.delete(toolCallId);
    if (!pending) {
        return;
    }
    try {
        let after = null;
        if (capturableFile(pending.path)) {
            after = readFileSync(pending.path, "utf8");
        }
        if (pending.before === null && after === null) {
            return;
        }
        appendFileSync(
            path.join(changeSessionDir, "file-changes.jsonl"),
            JSON.stringify({ tool, path: pending.path, before: pending.before, after, fp: fingerprint(tool, argsJson) }) + "\n",
            "utf8");
    } catch {
        // 捕获失败不影响流程
    }
}

/** 和 pi 自己的路径归一保持一致（pi 的 dist/utils/paths.js）：去掉行首的 @、全角空格、Git Bash 的 /c/ 写法、~、file://。 */
function normalize(input) {
    let p = input.replace(UNICODE_SPACES, " ");
    if (p.startsWith("@")) {
        p = p.slice(1);
    }
    if (WIN && p.startsWith("/") && !p.startsWith("//") && !p.includes("\\")) {
        const m = p.match(/^\/(?:mnt\/|cygdrive\/)?([a-z])(?:\/(.*))?$/i);
        if (m) {
            p = m[1].toUpperCase() + ":\\" + (m[2] ?? "").replace(/\//g, "\\");
        }
    }
    const home = homedir();
    if (p === "~") {
        return home;
    }
    if (p.startsWith("~/") || (WIN && p.startsWith("~\\"))) {
        return path.join(home, p.slice(2));
    }
    if (/^file:\/\//.test(p)) {
        try {
            return fileURLToPath(p);
        } catch {
            // 不是合法的 file URL：按原样当路径，和 pi 一样会在真正读的时候报错
        }
    }
    return p;
}

function resolveIn(p, cwd) {
    const normalized = normalize(p);
    return path.isAbsolute(normalized) ? path.resolve(normalized) : path.resolve(normalize(cwd), normalized);
}

/** 比较用的键：Windows 上不区分大小写；realpath 在个别平台上带回的 \\?\ 前缀去掉。 */
function key(p) {
    let k = WIN ? p.toLowerCase() : p;
    if (k.startsWith("\\\\?\\")) {
        k = k.slice(4);
    }
    return k.replace(/\//g, path.sep);
}

function isWithin(parent, child) {
    const a = key(parent);
    const b = key(child);
    return b === a || b.startsWith(a.endsWith(path.sep) ? a : a + path.sep);
}

/** 跟着符号链接走到底的真实路径；路径自己还不存在时取最近的已存在祖先再拼回剩下的部分；实在取不到返回 null。 */
function realish(p) {
    let current = p;
    const tail = [];
    for (;;) {
        try {
            const real = realpathSync(current);
            return tail.length ? path.join(real, ...tail) : real;
        } catch {
            const parent = path.dirname(current);
            if (parent === current) {
                return null;
            }
            tail.unshift(path.basename(current));
            current = parent;
        }
    }
}

function listDir(dir) {
    try {
        return readdirSync(dir);
    } catch {
        return null;
    }
}

/**
 * roots（平台自身的路径）里不许碰的子树（给 bash 的文本比对用），相对「要留出的路径」来算：工作目录 cwd，
 * 和智能体自己的技能目录 kits（技能正文就是靠 read 工具读的，两种模式下都要能读）。留出的路径落在 root 里面时，
 * 沿着 root → 它 这条链逐级看，每一级里除链上下一个目录以外的条目都不许碰；到了它自己这一级就停，它里面的东西是允许的。
 * 链上的目录自己不列进来（文件类工具对它们的判断见 fileVerdict）：bash 命令里沿链往下写是正常用法，
 * 提到链上目录本身算不算越界，由 bashVerdict 按「后面跟的是不是这条链」来判。
 */
function forbiddenSubtrees(roots, cwd, kits = []) {
    const trees = [];
    for (const root of roots) {
        // 只留最外层的留出路径（被别的留出路径套着的不再单算）
        const kept = [];
        for (const p of [cwd, ...kits]) {
            if (isWithin(root, p) && !kept.some((k) => isWithin(k, p))) {
                kept.push(p);
            }
        }
        if (kept.length === 0) {
            trees.push(root);
            continue;
        }
        // pending：在某个留出路径的上层、还要进去看下一级的目录
        let pending = [root];
        while (pending.length > 0) {
            const next = [];
            for (const dir of pending) {
                for (const child of listDir(dir) ?? []) {
                    const target = path.join(dir, child);
                    if (kept.some((k) => key(target) === key(k))) {
                        continue;   // 留出的路径自己：里面的东西是允许的
                    }
                    if (kept.some((k) => isWithin(target, k))) {
                        next.push(target);
                    } else {
                        trees.push(target);
                    }
                }
            }
            pending = next;
        }
    }
    return trees;
}

/**
 * 一次文件类工具调用的结论：null = 放行；否则是拒绝的原因标签（outside / platform）。
 * readOnly：只读的工具（read / ls / find / grep）。写流里工作目录之外只有技能目录（kits）能读，写仍然不许。
 * deny 模式：目标（按真实路径算）落在平台自身的路径（roots）里、且不在留出的路径（工作目录 / 技能目录）里面才拒绝。
 */
export function fileVerdict(target, cwd, mode, roots, kits = [], readOnly = true) {
    const resolved = resolveIn(target, cwd);
    const real = realish(resolved);
    const under = (parent) => isWithin(parent, resolved) && !(real && !isWithin(realish(parent) ?? parent, real));
    const escapes = (parent) => real && !isWithin(realish(parent) ?? parent, real);
    if (mode === "workspace") {
        // 工作目录里的符号链接指向外面：按真实路径算
        if (isWithin(cwd, resolved) && !escapes(cwd)) {
            return null;
        }
        if (readOnly && kits.some((kit) => isWithin(kit, resolved) && !escapes(kit))) {
            return null;
        }
        return "outside";
    }
    const landsIn = (parent) => isWithin(parent, resolved) || (real && isWithin(realish(parent) ?? parent, real));
    // 工作目录只有在平台路径里面时才算留出（工作目录是用户主目录这种「套着平台路径」的情况不算）
    const kept = roots.some((root) => isWithin(root, cwd)) ? [cwd, ...kits] : [...kits];
    if (roots.some(landsIn) && !kept.some(landsIn)) {
        return "platform";
    }
    return null;
}

/** 一条路径在命令文本里可能出现的写法（都转成小写）：正斜杠、反斜杠、Git Bash 的 /c/ 写法、~ 和几个环境变量开头的写法。 */
function spellings(f) {
    const out = new Set();
    const lower = f.toLowerCase();
    const fwd = lower.replace(/\\/g, "/");
    out.add(lower);
    out.add(fwd);
    const m = fwd.match(/^([a-z]):\/(.*)$/);
    if (m) {
        out.add(`/${m[1]}/${m[2]}`);
        out.add(`/mnt/${m[1]}/${m[2]}`);
    }
    const home = homedir();
    if (isWithin(home, f)) {
        const rel = path.relative(home, f);
        const relFwd = rel.toLowerCase().replace(/\\/g, "/");
        const relBack = rel.toLowerCase().replace(/\//g, "\\");
        for (const base of ["~", "$home", "${home}", "%userprofile%", "$userprofile", "${userprofile}"]) {
            out.add(`${base}/${relFwd}`);
            out.add(`${base}\\${relBack}`);
        }
    }
    return [...out];
}

/**
 * 一条 bash 命令的结论：null = 放行；否则是它指向的那个不许碰的路径。
 * kits：智能体自己的技能目录（命令里 cat 技能正文是正常用法）。
 */
export function bashVerdict(command, forbidden, roots = [], cwd = process.cwd(), kits = []) {
    const lower = String(command ?? "").toLowerCase().replace(UNICODE_SPACES, " ");
    const slashed = lower.replace(/\\/g, "/");
    // 双引号里的路径常写成 c:\\Users\\…：连着的斜杠压成一个再比
    const squashed = slashed.replace(/\/{2,}/g, "/");
    for (const tree of forbidden) {
        for (const spelling of spellings(tree)) {
            if (spelling.includes("\\")) {
                if (lower.includes(spelling) || squashed.includes(spelling.replace(/\\/g, "/"))) {
                    return tree;
                }
            } else if (slashed.includes(spelling) || squashed.includes(spelling)) {
                return tree;
            }
        }
    }
    // 套着留出路径（工作目录 / 技能目录）的那几级平台目录：命令里提到它，只能沿着「通到留出路径」的那几条往下写
    // （ls -R ~/.hisi-devtool 会把旁边那些枝整个列出来）
    for (const root of roots) {
        const chains = [cwd, ...kits].filter((p) => isWithin(root, p))
                .map((p) => path.relative(root, p).split(path.sep).filter(Boolean).join("/").toLowerCase())
                .filter((chain) => chain !== "");
        if (chains.length === 0) {
            continue;
        }
        for (const spelling of spellings(root)) {
            if (spelling.includes("\\")) {
                continue;
            }
            const text = squashed.includes(spelling) ? squashed : slashed;
            let from = 0;
            let at;
            while ((at = text.indexOf(spelling, from)) >= 0) {
                from = at + spelling.length;
                const after = text.slice(from);
                // 后面紧跟的不是路径分隔符（.hisi-devtool-backup 这种别的目录）：不算提到它
                if (after !== "" && !after.startsWith("/")) {
                    continue;
                }
                if (chains.some((chain) => after.startsWith("/" + chain))) {
                    continue;
                }
                return root;
            }
        }
    }
    // 相对路径（cat ../../secret.key、cat .env.local 这种最常见的写法）：按当前目录解析出来再对一次。
    // 绝对路径已经在上面按各种写法比过了，这里只看相对的；cd / pushd 换目录后，后面的相对路径按换了之后的目录算
    // （换到哪儿说不清的——变量、通配符——后面的相对路径就对不了了）
    let current = cwd;
    let previous = "";
    for (const raw of String(command ?? "").split(/[\s"'`|;&<>()]+/)) {
        const token = raw.replace(/^--?[^=]*=/, "").replace(/[,;:]+$/, "");
        if ((previous === "cd" || previous === "pushd") && token !== "" && !token.startsWith("-")) {
            if (/[*?{}$]/.test(token) || current === null) {
                current = null;
            } else {
                const target = resolveIn(token, current);
                if (landsOnForbidden(target, forbidden)) {
                    return target;
                }
                current = target;
            }
            previous = token;
            continue;
        }
        if (current !== null && looksLikePath(token) && !path.isAbsolute(normalize(token))) {
            const resolved = resolveIn(token, current);
            if (landsOnForbidden(resolved, forbidden)) {
                return resolved;
            }
        }
        previous = token;
    }
    return null;
}

function landsOnForbidden(resolved, forbidden) {
    return forbidden.some((tree) => isWithin(tree, resolved));
}

/** 像路径的词：以 . 或 ~ 开头，或者带路径分隔符。带通配符、变量、URL 的不算。 */
function looksLikePath(token) {
    if (token === "" || /[*?{}$]/.test(token) || /^[a-z][a-z0-9+.-]*:\/\//i.test(token)) {
        return false;
    }
    return token.startsWith(".") || token.startsWith("~") || token.includes("/") || token.includes("\\");
}

const REASON_FILE_OUTSIDE = (tool, target) =>
    `${tool} 被拒绝：路径 ${target} 不在本次任务的工作区内。只能读写当前工作目录里的文件（相对路径，或工作目录内的绝对路径）。`
    + "工作区外需要的信息请用图谱工具（kg_*）查，查不到就把缺什么写进结论里，不要去读别的目录。";
const REASON_FILE_PLATFORM = (tool, target) =>
    `${tool} 被拒绝：路径 ${target} 属于平台自身的目录，不在智能体可读的范围内。需要项目里的信息请用图谱工具（kg_*）查，`
    + "查不到就把缺什么写进结论里。";
const REASON_BASH = "bash 被拒绝：命令指向了平台自身的目录（工作区之外）。只能在当前工作目录里操作；"
    + "缺什么资料请用图谱工具查，或把缺的内容写进结论，不要去翻平台自己的文件。";
const REASON_BASH_RISK = (pattern) =>
    `bash 被拒绝：命令命中高危模式（${pattern}）。开发任务不需要这类破坏性/系统级命令；`
    + "确有必要请写进交付说明由人执行。";

// ── bash 高危模式（2026-12-22，Piora 内核借鉴 F3：shell-guard 的风险策略）──
// 平台路径拦截挡「碰哪」，这里挡「干什么」：递归强删、格式化、关停系统、提权、挖矿/外联下载执行这类
// 开发任务用不到、出错了不可逆的命令。词面粗筛（假阳性宁可信其有——模型换个写法就能绕，这是兜底不是硬墙）。
const RISK_PATTERNS = [
    // rm 带 r 或 f 旗标（-rf / -fr / -r 都算；词面兜底，宁严勿松）。
    // 例外：目标是常见构建产物目录名（开发清理的日常操作）时放行——rm -rf target/build/dist/out/node_modules 等
    { id: "递归强删", re: /\brm\s+-[a-zA-Z]*[rf][a-zA-Z]*\s+(?:\.\/)?(target|build|dist|out|node_modules|\.gradle|coverage|\.idea|\.next)(?:\s|$)/i, allow: true },
    { id: "递归强删", re: /\brm\s+-[a-zA-Z]*[rf][a-zA-Z]*\b/i },
    { id: "Windows 递归强删", re: /\b(rd|rmdir)\s+\/s/i },
    { id: "del 全盘", re: /\bdel\s+\/[sq]\b/i },
    { id: "格式化磁盘", re: /\bformat\s+[a-z]:/i },
    { id: "关停系统", re: /\b(shutdown|reboot|poweroff|halt)\b/i },
    { id: "提权执行", re: /\b(sudo|su\s+-|runas)\b/i },
    { id: "改写注册表", re: /\breg\s+(add|delete)\b/i },
    { id: "外联下载即执行", re: /(curl|wget|Invoke-WebRequest)[^\n|;&]*(\|\s*(sh|bash|cmd|powershell)|-o\s+\S+\.(exe|msi|dll)\s*&&)/i },
];

function bashRisk(command) {
    // 先看放行模式（常见开发清理），再看拦截模式
    const text = String(command ?? "");
    if (RISK_PATTERNS.some((p) => p.allow && p.re.test(text))) {
        return null;
    }
    const hit = RISK_PATTERNS.find((p) => !p.allow && p.re.test(text));
    return hit ? hit.id : null;
}

export default function (pi) {
    const mode = process.env.HISI_GUARD_MODE || "off";
    if (mode !== "workspace" && mode !== "deny") {
        return;
    }
    const roots = (process.env.HISI_PLATFORM_PATHS || "")
        .split(path.delimiter).map((s) => s.trim()).filter(Boolean).map((p) => path.resolve(p))
        // 盘符根目录不是「平台自身的路径」。2026-12-21 真机：后端跑在 jar 里时，代码来源被解析成了 zip 文件系统里的根「/」，
        // 换成 Windows 路径就是 C:\——整个 C 盘成了平台目录，项目自己反而读不了。后端那边已经修了取法，这里再挡一道
        .filter((p) => path.parse(p).root !== p);
    // 智能体自己的技能目录：技能正文（SKILL.md 和它带的其他文件）是靠 read 工具读的，不算平台自身的文件
    const kits = (process.env.HISI_SKILL_PATHS || "")
        .split(path.delimiter).map((s) => s.trim()).filter(Boolean).map((p) => path.resolve(p));
    // 流程专属的可读目录（HISI_EXTRA_READ_PATHS）：和技能目录同待遇——只读工具两种模式都可读、bash 沿链放行。
    // 2026-12-22 真机：架构深度分析的证据包落 ~/.hisi-devtool/arch-evidence/，后端把路径交给模型去 read，
    // 却被这里当平台目录拦了（深度分析在测试窗口里做不完）——证据目录不是平台机密，加进来
    const readable = kits.concat((process.env.HISI_EXTRA_READ_PATHS || "")
        .split(path.delimiter).map((s) => s.trim()).filter(Boolean).map((p) => path.resolve(p)));

    pi.registerCommand("hisi-guard", {
        description: "HiSi 工作区护栏已加载（空命令，供后端核对）",
        handler: async () => {},
    });

    pi.on("tool_call", (event, ctx) => {
        const cwd = path.resolve(ctx?.cwd || process.cwd());
        // 审计先行：执行前打审计行（后端 PiProcess 转发落库），然后过门禁，再走工作区裁决
        const argsJson = JSON.stringify(event.input ?? {});
        const fp = fingerprint(event.toolName, argsJson);
        console.error(`[hisi-guard] audit ${JSON.stringify({ s: auditSession, tool: event.toolName, args: argsJson.slice(0, 500), fp })}`);
        if ((permMode === "ask" || permMode === "review") && GATED_TOOLS.has(event.toolName)
                && !readApprovals().some((a) => a.tool === event.toolName && a.fingerprint === fp)) {
            console.error(`[hisi-guard] pending-approval ${JSON.stringify({ s: auditSession, tool: event.toolName, args: argsJson.slice(0, 500), fp })}`);
            return {
                block: true,
                reason: `工具 ${event.toolName} 需要批准（工具门禁 ${permMode} 模式，这次调用没有匹配的授权）。`
                    + "请在平台的工具审批里批准后，让智能体重试这一次调用。",
            };
        }
        if (event.toolName === "write" || event.toolName === "edit") {
            // 改动捕获：执行前读旧内容（路径按当前 cwd 解析；写工具的目标在工作区内，由下面的 fileVerdict 裁决）
            captureBefore(event.toolCallId, resolveIn(event.input?.path, cwd));
        }
        if (FILE_TOOLS.has(event.toolName)) {
            const target = event.input?.path;
            if (typeof target !== "string" || target === "") {
                return undefined;
            }
            const verdict = fileVerdict(target, cwd, mode, roots, readable, READ_FILE_TOOLS.has(event.toolName));
            if (verdict) {
                // 带上命中的那一枝：真机上排查误拦时要看它（2026-12-21 整个 C 盘被当成平台目录，就是这样查出来的）
                const resolved = resolveIn(target, cwd);
                const tree = mode === "deny" ? forbiddenSubtrees(roots, cwd, readable).find((t) => isWithin(t, resolved)) : null;
                console.error(`[hisi-guard] blocked ${event.toolName} (${verdict}): ${target}` + (tree ? ` [under ${tree}]` : ""));
                return {
                    block: true,
                    reason: verdict === "outside" ? REASON_FILE_OUTSIDE(event.toolName, target) : REASON_FILE_PLATFORM(event.toolName, target),
                };
            }
            return undefined;
        }
        if (event.toolName === "bash") {
            const command = event.input?.command;
            const risk = bashRisk(command);
            if (risk) {
                console.error(`[hisi-guard] blocked bash (risk:${risk}) [${String(command ?? "").slice(0, 120)}]`);
                return { block: true, reason: REASON_BASH_RISK(risk) };
            }
            const hit = bashVerdict(command, forbiddenSubtrees(roots, cwd, readable), roots, cwd, readable);
            if (hit) {
                console.error(`[hisi-guard] blocked bash (platform dir) [${hit}]`);
                return { block: true, reason: REASON_BASH };
            }
        }
        return undefined;
    });

    // 工具结果回执：后端据此补「结果是否出错」一列；write/edit 的结果回来后把前后内容落文件改动账
    pi.on("tool_result", (event) => {
        if (!event?.toolName) {
            return;
        }
        const argsJson = JSON.stringify(event.input ?? event.args ?? {});
        const fp = fingerprint(event.toolName, argsJson);
        console.error(`[hisi-guard] audit-result ${JSON.stringify({ s: auditSession, tool: event.toolName, fp, err: event.isError ? 1 : 0 })}`);
        if (event.toolName === "write" || event.toolName === "edit") {
            captureAfter(event.toolCallId, event.toolName, argsJson);
        }
    });
}
