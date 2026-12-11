#!/usr/bin/env node
/**
 * HiSi 运行时启动器（参考实现）
 * ------------------------------------------------------------------
 * 作用：把一台电脑注册成平台的「运行时」，持续心跳，并认领平台派给它的任务。
 * 环境：Node.js 18+，零依赖，Windows / macOS / Linux 通用。
 *
 * 用法（在命令行里执行）：
 *   node hisi-runtime.cjs --server http://平台地址:8080 --owner 你的账号名 --name 我的电脑名
 *
 * 常用参数：
 *   --server    平台地址（必填），例如 http://10.0.0.8:8080
 *   --owner     你的平台账号名（必填），平台按它归集运行时
 *   --name      这台机器的名字（必填），在平台「运行时」页能看到
 *   --location  local（默认，成员本机）或 remote（远程环境）
 *   --exec      认领到任务后要执行的命令；命令后面会自动追加 issue 编号。
 *               不填 = 只演练链路（上报「收到任务」后完成），不执行实际工作。
 *   --once      只注册 + 心跳一次就退出，用来验证能不能连上平台
 *   --state     保存注册信息的文件路径（默认 ~/.hisi-devtool/runtime-<name>.json）
 *
 * 注意：注册信息（含运行时令牌）保存在本机 --state 文件里。令牌 30 天有效；
 *      请不要重复删除该文件后重启，否则平台上会多出一条同名运行时。
 */
'use strict';

const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { exec } = require('node:child_process');

const PROTOCOL_VERSION = '1';
const REQUEST_TIMEOUT_MS = 15000;
const CLAIM_INTERVAL_MS = 5000;
const MAX_TRANSCRIPT_CHARS = 60000;

function parseArgs(argv) {
  const args = { location: 'local', once: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const key = a.slice(2);
    if (key === 'once') {
      args.once = true;
    } else {
      args[key] = argv[i + 1];
      i += 1;
    }
  }
  return args;
}

function log(message) {
  const ts = new Date().toLocaleString('zh-CN', { hour12: false });
  console.log(`[${ts}] ${message}`);
}

function exitWith(message) {
  console.error(message);
  console.error('\n用法：node hisi-runtime.cjs --server http://平台地址:8080 --owner 你的账号名 --name 我的电脑名 [--exec "命令"] [--once]');
  process.exit(2);
}

async function call(server, method, apiPath, body, headers) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
  try {
    const res = await fetch(server.replace(/\/+$/, '') + '/api/v1/runtime' + apiPath, {
      method,
      signal: controller.signal,
      headers: {
        'Content-Type': 'application/json',
        'protocol-version': PROTOCOL_VERSION,
        ...(headers || {}),
      },
      body: body == null ? undefined : JSON.stringify(body),
    });
    let json = null;
    try {
      json = await res.json();
    } catch {
      json = null;
    }
    return { code: json && typeof json.code === 'number' ? json.code : res.status, data: json && json.data, message: json && json.message };
  } finally {
    clearTimeout(timer);
  }
}

function statePathOf(args) {
  if (args.state) return path.resolve(args.state);
  return path.join(os.homedir(), '.hisi-devtool', `runtime-${args.name}.json`);
}

function loadState(file) {
  try {
    return JSON.parse(fs.readFileSync(file, 'utf8'));
  } catch {
    return {};
  }
}

function saveState(file, state) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, JSON.stringify(state, null, 2), 'utf8');
}

async function register(server, args, file, state) {
  const res = await call(server, 'POST', '/register', {
    owner: args.owner, name: args.name, version: '1.0', location: args.location,
  });
  if (res.code !== 200 || !res.data || !res.data.runtimeToken) {
    throw new Error(`注册失败：${res.message || ('HTTP ' + res.code)}`);
  }
  state.runtimeId = res.data.runtimeId;
  state.runtimeToken = res.data.runtimeToken;
  state.heartbeatIntervalMs = res.data.heartbeatIntervalMs || 15000;
  state.server = server;
  saveState(file, state);
  log(`已注册：runtimeId=${state.runtimeId}（注册信息已保存到 ${file}）`);
}

async function heartbeat(server, state) {
  return call(server, 'POST', `/${state.runtimeId}/heartbeat`, {}, { 'X-Runtime-Token': state.runtimeToken });
}

/** 真正干活的地方：接了 --exec 就执行它（参数追加 issue 编号），否则只演练链路。 */
function runWork(args, task) {
  const issueRef = task.issueId ? `#${task.issueId}` : '(未关联 issue)';
  if (!args.exec) {
    return Promise.resolve(
      `[参考启动器] 收到任务 ${task.taskId}（issue ${issueRef}）。\n`
      + '没有配置 --exec，这里只演练链路、不执行实际工作。\n'
      + '接入时把 --exec 指向你的执行程序（例如本机的编码智能体命令），它会收到 issue 编号作为参数，标准输出会作为对话记录回传平台。');
  }
  return new Promise((resolve, reject) => {
    exec(`${args.exec} ${task.issueId || ''}`.trim(), { timeout: 30 * 60 * 1000, maxBuffer: 10 * 1024 * 1024 }, (err, stdout, stderr) => {
      if (err) {
        reject(new Error(`执行程序退出码异常：${err.message}\n${String(stderr || '').slice(0, 2000)}`));
      } else {
        resolve(String(stdout || ''));
      }
    });
  });
}

async function claimOnce(server, state, args) {
  const claimed = await call(server, 'POST', '/claim', {}, { 'X-Runtime-Token': state.runtimeToken });
  const task = claimed && claimed.data && claimed.data.task;
  if (!task || !task.taskId) return false;
  log(`认领到任务 ${task.taskId}（issue ${task.issueId || '-'}）`);
  const taskHeaders = { 'X-Task-Token': task.taskToken };
  // dispatchedAt 必须原样回传：平台据此确认没有认领到已被改派的任务
  const started = await call(server, 'POST', `/${task.taskId}/start`, { dispatchedAt: task.dispatchedAt }, taskHeaders);
  if (started.code !== 200) {
    log(`任务 ${task.taskId} 未能开始（${started.message || started.code}），放弃执行`);
    return true;
  }
  await call(server, 'POST', `/${task.taskId}/progress`, { progress: 10 }, taskHeaders);
  const beganAt = Date.now();
  try {
    const transcript = await runWork(args, task);
    await call(server, 'POST', `/${task.taskId}/messages`, {
      seq: 1, type: 'text', content: transcript.slice(0, MAX_TRANSCRIPT_CHARS), outputTruncated: transcript.length > MAX_TRANSCRIPT_CHARS,
    }, taskHeaders);
    await call(server, 'POST', `/${task.taskId}/progress`, { progress: 100 }, taskHeaders);
    const done = await call(server, 'POST', `/${task.taskId}/complete`, { durationMs: Date.now() - beganAt }, taskHeaders);
    log(done.code === 200 ? `任务 ${task.taskId} 已完成` : `任务 ${task.taskId} 完成上报失败（${done.message || done.code}）`);
  } catch (err) {
    await call(server, 'POST', `/${task.taskId}/fail`, { reason: String(err.message || err).slice(0, 1000) }, taskHeaders);
    log(`任务 ${task.taskId} 失败：${err.message || err}`);
  }
  return true;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (!args.server || !args.owner || !args.name) {
    exitWith('缺少必填参数：--server、--owner、--name 都要提供。');
  }
  const file = statePathOf(args);
  const state = loadState(file);

  // 首次运行 → 注册；之前注册过 → 先试心跳，令牌被吊销/过期（401）时重新注册
  if (!state.runtimeToken) {
    await register(args.server, args, file, state);
  } else {
    const probe = await heartbeat(args.server, state);
    if (probe.code === 401) {
      log('本机保存的运行时令牌已失效（可能被吊销或过期），重新注册');
      await register(args.server, args, file, state);
    }
  }

  const beat = await heartbeat(args.server, state);
  if (beat.code !== 200) {
    console.error(`心跳失败：${beat.message || beat.code}。请检查 --server 地址和网络。`);
    process.exit(1);
  }

  if (args.once) {
    console.log(`HISI_RUNTIME_OK runtimeId=${state.runtimeId} status=online`);
    return;
  }

  log(`运行中：每 ${Math.round((state.heartbeatIntervalMs || 15000) / 1000)} 秒心跳，每 ${CLAIM_INTERVAL_MS / 1000} 秒看一眼有没有新任务。Ctrl+C 退出。`);
  let busy = false;
  setInterval(() => {
    heartbeat(args.server, state).then(res => {
      if (res.code === 401) {
        console.error('运行时令牌已失效（可能被管理员吊销）。请重新启动启动器完成注册。');
        process.exit(1);
      }
    }).catch(err => log(`心跳出错（稍后重试）：${err.message}`));
  }, state.heartbeatIntervalMs || 15000);
  setInterval(async () => {
    if (busy) return;
    busy = true;
    try {
      await claimOnce(args.server, state, args);
    } catch (err) {
      log(`认领出错（稍后重试）：${err.message || err}`);
    } finally {
      busy = false;
    }
  }, CLAIM_INTERVAL_MS);
}

main().catch(err => {
  console.error(`启动器退出：${err.message || err}`);
  process.exit(1);
});
