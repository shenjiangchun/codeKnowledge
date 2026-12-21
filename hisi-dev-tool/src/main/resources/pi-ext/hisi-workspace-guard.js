/**
 * HiSi 工作区护栏 —— pi 扩展，由后端在启动每个带文件工具的 agent 流时用 --extension 显式加载。
 *
 * 智能体的文件类工具（read / write / edit / ls / find / grep）落在哪里、bash 命令指向哪里，在这里过一道：
 *   workspace 模式（写流：工作台开发、团队链开发）—— 工作目录是唯一许读写的范围，工作目录之外一律拒绝；
 *   deny 模式（只读分析流）—— 工作目录只是其中一个项目，不设范围，但不许碰平台自身的路径。
 * bash 两种模式都查：命令指向平台自身的路径时拒绝。
 *
 * 平台自身的路径（HISI_PLATFORM_PATHS，按 path.delimiter 分隔；多数是目录，程序包和 .env.local 是文件）里如果有工作目录
 * （工作台的 worktree 默认就建在 <用户目录>/.hisi-devtool/worktrees 下），不许碰的是它里面除「工作目录这一条链」以外的每一枝，
 * 链上各级目录本身不算，工作目录里面的东西是本次任务的。
 *
 * 做不到的事，说在前面：bash 是一个 shell，先 cd 到别处再用相对路径（cd ~ && cat .hisi-devtool/secret.key）、
 * 用变量拼路径、用短文件名（PROGRA~1），这里的文本比对拦不住。文件类工具的限制是硬的，bash 这一条只兜常见情形
 * （绝对路径的各种写法、带 .. 的相对路径、以 . 开头的相对路径）。
 *
 * 另注册一个空命令 hisi-guard：后端启动 pi 后用 get_commands 核对它在不在，不在就说明这个扩展没加载上，拒绝往下跑
 * （pi 加载扩展失败时只记一条日志、照常运行）。
 */

import { readdirSync, realpathSync } from "node:fs";
import { homedir } from "node:os";
import * as path from "node:path";
import { fileURLToPath } from "node:url";

const FILE_TOOLS = new Set(["read", "write", "edit", "ls", "find", "grep"]);
const UNICODE_SPACES = /[\u00A0\u2000-\u200A\u202F\u205F\u3000]/g;
const WIN = process.platform === "win32";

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

/** roots（平台自身的路径）里不许碰的子树，相对工作目录 cwd 来算。 */
function forbiddenSubtrees(roots, cwd) {
    const out = [];
    for (const root of roots) {
        if (!isWithin(root, cwd)) {
            out.push(root);
            continue;
        }
        // 工作目录在 root 里面：沿着 root → cwd 这条链逐级看，每一级里除链上下一个目录以外的条目都不许碰；
        // 到了工作目录自己这一级就停，它里面的东西是本次任务的
        let dir = root;
        const segs = path.relative(root, cwd).split(path.sep).filter(Boolean);
        for (let i = 0; i < segs.length; i++) {
            const next = key(segs[i]);
            for (const child of listDir(dir) ?? []) {
                if (key(child) !== next) {
                    out.push(path.join(dir, child));
                }
            }
            dir = path.join(dir, segs[i]);
        }
        if (segs.length === 0) {
            for (const child of listDir(dir) ?? []) {
                out.push(path.join(dir, child));
            }
        }
    }
    return out;
}

/** 一次文件类工具调用的结论：null = 放行；否则是拒绝的原因标签（outside / platform）。 */
export function fileVerdict(target, cwd, mode, forbidden) {
    const resolved = resolveIn(target, cwd);
    const real = realish(resolved);
    if (mode === "workspace") {
        if (!isWithin(cwd, resolved)) {
            return "outside";
        }
        // 工作目录里的符号链接指向外面：按真实路径算
        return real && !isWithin(realish(cwd) ?? cwd, real) ? "outside" : null;
    }
    for (const tree of forbidden) {
        if (isWithin(tree, resolved)) {
            return "platform";
        }
        if (real && isWithin(realish(tree) ?? tree, real)) {
            return "platform";
        }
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

/** 一条 bash 命令的结论：null = 放行；否则是它指向的那个不许碰的路径。 */
export function bashVerdict(command, forbidden, roots = [], cwd = process.cwd()) {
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
    // 套着工作目录的那几级平台目录：命令里提到它，只能沿着「通到工作目录」的那一条往下写
    // （ls -R ~/.hisi-devtool 会把旁边那些枝整个列出来）
    for (const root of roots) {
        if (!isWithin(root, cwd)) {
            continue;
        }
        const chain = path.relative(root, cwd).split(path.sep).filter(Boolean).join("/").toLowerCase();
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
                if (chain !== "" && after.startsWith("/" + chain)) {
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

export default function (pi) {
    const mode = process.env.HISI_GUARD_MODE || "off";
    if (mode !== "workspace" && mode !== "deny") {
        return;
    }
    const roots = (process.env.HISI_PLATFORM_PATHS || "")
        .split(path.delimiter).map((s) => s.trim()).filter(Boolean).map((p) => path.resolve(p));

    pi.registerCommand("hisi-guard", {
        description: "HiSi 工作区护栏已加载（空命令，供后端核对）",
        handler: async () => {},
    });

    pi.on("tool_call", (event, ctx) => {
        const cwd = path.resolve(ctx?.cwd || process.cwd());
        if (FILE_TOOLS.has(event.toolName)) {
            const target = event.input?.path;
            if (typeof target !== "string" || target === "") {
                return undefined;
            }
            const verdict = fileVerdict(target, cwd, mode, mode === "deny" ? forbiddenSubtrees(roots, cwd) : []);
            if (verdict) {
                console.error(`[hisi-guard] blocked ${event.toolName} (${verdict}): ${target}`);
                return {
                    block: true,
                    reason: verdict === "outside" ? REASON_FILE_OUTSIDE(event.toolName, target) : REASON_FILE_PLATFORM(event.toolName, target),
                };
            }
            return undefined;
        }
        if (event.toolName === "bash") {
            const hit = bashVerdict(event.input?.command, forbiddenSubtrees(roots, cwd), roots, cwd);
            if (hit) {
                console.error(`[hisi-guard] blocked bash (platform dir)`);
                return { block: true, reason: REASON_BASH };
            }
        }
        return undefined;
    });
}
