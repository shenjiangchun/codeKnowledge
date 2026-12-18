// 不开浏览器，先把每条路由、页签、抽屉和几条状态流渲染一遍，抓出抛错的页面与堆栈。
const fs = require('fs'), vm = require('vm'), path = require('path');
const SRC = __dirname + '/src';
const ctx = { window: {}, console, Date, Math, JSON, String, Array, Object };
vm.createContext(ctx);
for (const f of ['core.js', 'screens-a.js', 'screens-b.js', 'screens-c.js', 'screens-d.js', 'screens-e.js', 'screens-f.js', 'screens-g.js']) {
  vm.runInContext(fs.readFileSync(path.join(SRC, f), 'utf8'), ctx, { filename: f });
}
const H = ctx.window.HisiUI;
const cases = [
  ['/workbench', s => { s.ui.scope = 'all'; }], ['/workbench'], ['/workbench', s => { s.ui.scope = 'all'; s.ui.f.st = 'IGNORED'; }], ['/workbench', s => { s.ui.scope = 'all'; s.ui.q = 'zzz'; }],
  ['/workbench', s => { s.items = []; s.runs = []; }], ['/workbench', s => { s.projects = []; s.items = []; s.runs = []; s.reports = []; s.sessions = []; s.merges = []; }],
  ['/workbench/runs'], ['/workbench/runs', s => { s.ui.runFilter = 'bad'; }], ['/workbench/runs', s => { s.ui.runFilter = 'zzz'; }],
  ['/workbench/run/27'], ['/workbench/run/26'], ['/workbench/run/26', s => { s.ui.rejectOpen = true; }], ['/workbench/run/25', s => { s.ui.runTab = 'openspec'; }],
  ['/workbench/run/24'], ['/workbench/run/21'], ['/workbench/run/99'],
  ['/workbench/run/25', s => { ['chat', 'evidence', 'plan', 'spec', 'openspec', 'diff', 'tests', 'e2e', 'commit', 'log', 'zzz'].forEach(t => { const x = H.createState(); x.ui.route = '/workbench/run/25'; x.ui.runTab = t; H.render(x, { canvas: true }); }); }],
  ['/workbench/run/27', s => { ['chat', 'evidence', 'plan', 'spec', 'openspec', 'diff', 'tests', 'e2e', 'commit', 'log'].forEach(t => { const x = H.createState(); x.ui.route = '/workbench/run/27'; x.ui.runTab = t; H.render(x, { canvas: true }); }); }],
  ['/workbench/agent-session'],
  ['/insight/overview'], ['/insight/overview', s => { s.ui.scope = 'all'; }], ['/insight/overview', s => { s.ui.scope = 'order-center'; }],
  ['/insight/architecture'], ['/insight/graph'], ['/insight/dependencies'], ['/insight/dependencies', s => { s.ui.depTab = 'bridges'; }], ['/insight/dependencies', s => { s.ui.depTab = 'viol'; }],
  ['/insight/graph', s => { s.ui.scope = 'java-spring-test'; s.ui.scopeMore = ['hisi-dev-tool']; }],
  ['/diagnose/reports'], ['/diagnose/reports', s => { s.ui.repFilter = 'failed'; }], ['/diagnose/reports', s => { s.ui.repFilter = 'zzz'; }], ['/diagnose/reports', s => { s.ui.f.repProj = 'hisi-dev-tool'; }],
  ['/diagnose/search'], ['/diagnose/apm'], ['/diagnose/apm', s => { s.ui.apmTab = 'cases'; }],
  ...['3848924866', '384861767815270400', '384899100000000003', '384899100000000004', '384899100000000005', '384841155306721280', '384899200000000001', '384899200000000002'].map(id => ['/diagnose/report/' + id]),
  ['/change/requirement'], ['/change/requirement', s => { s.ui.reqNew = true; }], ['/change/requirement', s => { s.ui.reqNew = true; s.ui.reqKind = 'phase2'; }],
  ['/change/requirement', s => { s.ui.reqId = 's-4a2d'; }], ['/change/requirement', s => { s.ui.reqId = 's-4d81'; s.ui.reqTab = 'phase2'; }],
  ...['chat', 'impact', 'impl', 'verify', 'techplan'].map(t => ['/change/requirement', s => { s.ui.reqId = 's-4b3e'; s.ui.reqTab = t; }]),
  ...['chat', 'impact', 'impl', 'verify', 'techplan'].map(t => ['/change/requirement', s => { s.ui.reqId = 's-4f10'; s.ui.reqTab = t; }]),
  ['/change/requirement', s => { s.ui.reqId = 's-5d81'; }], ['/change/requirement', s => { s.ui.reqId = 's-5d81'; s.ui.reqTab = 'chat'; }],
  ['/change/requirement', s => { const x = s.sessions.find(y => y.id === 's-5d81'); x.status = 'WAITING_HITL'; x.node = 1; }],
  ['/change/requirement', s => { const x = s.sessions.find(y => y.id === 's-5d81'); x.status = 'WAITING_HITL'; x.node = 1; s.ui.hitlOpen = 'reject'; s.ui.hitlNote = '漏了管理端'; }],
  ['/change/requirement', s => { const x = s.sessions.find(y => y.id === 's-5d81'); x.status = 'WAITING_HITL'; x.node = 1; s.ui.hitlOpen = 'edit'; }],
  ['/change/requirement', s => { const x = s.sessions.find(y => y.id === 's-5d81'); x.status = 'WAITING_HITL'; x.node = 2; x.gate = 2; }],
  ['/change/requirement', s => { s.ui.reqId = 's-4e60'; }], ['/change/requirement', s => { s.ui.reqId = 's-4e60'; s.ui.reqTab = 'impact'; }],
  ['/change/merge'], ['/change/merge', s => { s.ui.mergeNew = true; }], ['/change/merge', s => { s.ui.mergeNew = true; s.ui.mergeMode = 'commit'; }], ['/change/merge', s => { s.ui.mergeNew = true; s.ui.mergeSource = 'fix/wb-r25-31fbb159'; }],
  ...['diff', 'impact', 'tests'].map(t => ['/change/merge', s => { s.ui.mergeTab = t; }]), ['/change/merge', s => { s.ui.mergeTab = 'diff'; s.ui.mergeFile = 5; }],
  ['/change/merge', s => { s.ui.mergeId = 'm-30'; }], ['/change/merge', s => { s.ui.mergeReject = true; s.ui.mergeNote = 'x'; }],
  ['/admin/projects'], ...['remote', 'groups', 'logs', 'schedules'].map(t => ['/admin/projects', s => { s.ui.adTab.projects = t; }]),
  ['/admin/skills'], ...['kits', 'prompts', 'glossary'].map(t => ['/admin/skills', s => { s.ui.adTab.skills = t; }]),
  ['/admin/settings'], ['/nope'], ['/call-chain/x'],
  // 抽屉
  ...['project', 'inbox', 'tray', 'assistant', 'palette', 'account', 'arch-report', 'suggest', 'arch-snap'].map(d => ['/workbench', s => { s.ui.scope = 'all'; s.ui.drawer = d; }]),
  ...['project', 'inbox', 'tray', 'assistant', 'account', 'arch-snap'].map(d => ['/insight/graph', s => { s.ui.drawer = d; }]),
  ...[18981, 16008, 27002, 26921, 26930, 19487, 99999].map(id => ['/workbench', s => { s.ui.drawer = 'item'; s.ui.arg = id; }]),
  ['/workbench', s => { s.ui.drawer = 'item'; s.ui.arg = 18981; const x = H.item(s, 18981); x.status = 'QUEUED'; x.runId = 28; }],
  ['/diagnose/reports', s => { s.ui.drawer = 'rep-snap'; s.ui.arg = '3848924866'; }],
  ['/diagnose/search', s => { s.ui.drawer = 'log-detail'; }],
  ...['scan', 'clone', 'remote'].map(sec => ['/admin/projects', s => { s.ui.drawer = 'add-project'; s.ui.arg2 = sec; }]),
  ...['', 'graph', 'vector'].map(sec => ['/admin/projects', s => { s.ui.drawer = 'project-actions'; s.ui.arg = 'hisi-dev-tool-v4'; s.ui.arg2 = sec; }]),
  ['/admin/projects', s => { s.ui.drawer = 'log-config'; }], ['/admin/projects', s => { s.ui.drawer = 'schedule-form'; }],
  ['/workbench', s => { s.ui.pal = '终端'; s.ui.drawer = 'palette'; }], ['/workbench', s => { s.ui.pal = 'zzzz'; s.ui.drawer = 'palette'; }],
  ['/workbench', s => { s.ui.drawer = 'inbox'; s.ui.toast = { text: '已忽略', undo: 16008 }; }]
];
let bad = 0, total = 0, noUndef = 0;
for (const [route, mutate] of cases) {
  const s = H.createState(); s.ui.route = route; s.ui.scope = 'java-spring-test';
  try {
    if (mutate) mutate(s);
    const html = H.render(s, { canvas: true }); total++;
    // 渲染结果里出现 undefined / NaN / [object Object]，说明某处取值没接上
    const junk = html.match(/undefined|NaN|\[object Object\]/g);
    if (junk) { noUndef++; console.log('JUNK', route, s.ui.drawer || '', s.ui.reqId || '', s.ui.reqTab || '', s.ui.mergeTab || '', s.ui.depTab || '', '->', junk.length, html.slice(Math.max(0, html.search(/undefined|NaN|\[object Object\]/) - 60), html.search(/undefined|NaN|\[object Object\]/) + 20).replace(/\s+/g, ' ')); }
  }
  catch (e) { bad++; console.log('FAIL', route, '-', e.message); console.log(String(e.stack).split('\n').slice(1, 4).join('\n')); }
}

// ── 状态流 ──
function tickUntil(s, pred, n) { for (let i = 0; i < (n || 200) && !pred(); i++) H.tick(s); return pred(); }
// 1) 在途已满 → 排队 → 前面的结束后自动开始 → 跑到 DONE
let s = H.createState(); s.now = Date.now();
let r = H.startRun(s, 18981); console.log('startRun (2 in flight) ->', r.ok, 'queued', r.queued, 'item', H.item(s, 18981).status);
tickUntil(s, () => H.run(s, 27).status === 'WAITING_CONFIRM'); H.confirmRun(s, 27, 'A', false);
tickUntil(s, () => H.run(s, 27).status === 'DONE', 400);
console.log('after #27 done -> #28', H.run(s, 28).status, '| item', H.item(s, 18981).status);
H.confirmRun; tickUntil(s, () => H.run(s, 28).status === 'WAITING_CONFIRM'); console.log('#28 ->', H.run(s, 28).status);
r = H.rejectRun(s, 28); tickUntil(s, () => H.run(s, 28).status === 'WAITING_CONFIRM'); console.log('#28 after reject ->', H.run(s, 28).status, 'iter', H.run(s, 28).iter);
H.confirmRun(s, 28, 'B', true); tickUntil(s, () => H.run(s, 28).status === 'DONE', 400);
console.log('#28 ->', H.run(s, 28).status, 'commit', H.run(s, 28).commit, '| item', H.item(s, 18981).status, '| summary', JSON.stringify([s.summary.done, s.summary.p0, s.summary.cleared7d]));
// 2) 中断 → 继续
s = H.createState(); console.log('resume INTERRUPTED ->', H.resumeRun(s, 24), H.run(s, 24).status, H.item(s, 18981).status);
// 3) 忽略 → 撤销（恢复）
s = H.createState(); H.ignoreItem(s, 16008); console.log('ignore -> p2', s.summary.p2, '| restore ->', H.restoreItem(s, 16008), 'p2', H.summary || s.summary.p2, H.item(s, 16008).status);
// 4) 需求分析：澄清 → 确认影响面 → 驳回重跑 → 再确认 → 确认实现方案 → 完成 → 生成技术方案
s = H.createState(); s.now = Date.now();
console.log('clarify ->', H.answerClarify(s, 's-4c9f', ['是', '返回 409']), H.session(s, 's-4c9f').status, 'gate', H.session(s, 's-4c9f').gate);
tickUntil(s, () => H.session(s, 's-4c9f').status === 'WAITING_HITL'); let x = H.session(s, 's-4c9f'); console.log('gate1 ->', x.status, 'node', x.node);
H.rejectNode(s, 's-4c9f', '漏了管理端'); tickUntil(s, () => H.session(s, 's-4c9f').status === 'WAITING_HITL'); x = H.session(s, 's-4c9f'); console.log('after reject ->', x.status, 'node', x.node, 'notes', x.notes.length);
H.approveNode(s, 's-4c9f'); tickUntil(s, () => H.session(s, 's-4c9f').status === 'WAITING_HITL'); x = H.session(s, 's-4c9f'); console.log('gate2 ->', x.status, 'node', x.node);
H.approveNode(s, 's-4c9f'); tickUntil(s, () => H.session(s, 's-4c9f').status === 'DONE'); x = H.session(s, 's-4c9f'); console.log('done ->', x.status, 'node', x.node, 'plan', x.plan);
console.log('generatePlan ->', H.generatePlan(s, 's-4c9f'), H.session(s, 's-4c9f').plan, '| decisions left', H.decisions(s).length, '| failures', H.failures(s).length);
console.log('rerun ->', H.rerunSession(s, 's-4c9f'), H.session(s, 's-4c9f').status, '| abort ->', tickUntil(s, () => false, 2) || H.abortSession(s, 's-4c9f'), H.session(s, 's-4c9f').status);
// 5) 合入：新建 → 确认；报告：删除
s = H.createState(); s.ui.mergeSource = 'feature/order-export'; s.ui.mergeTarget = 'release/1.2';
let m = H.startMerge(s); console.log('startMerge ->', m.ok, m.id, s.merges[0].source, '→', s.merges[0].target);
console.log('mergeConfirm ->', H.mergeConfirm(s, m.id), s.merges[0].status, '| deleteReport ->', H.deleteReport(s, '384899200000000002'), s.reports.length, H.deleteReport(s, 'nope'));
// 6) 多项目范围
s = H.createState(); s.ui.scope = 'java-spring-test'; s.ui.scopeMore = ['hisi-dev-tool'];
console.log('scopeIds ->', JSON.stringify(H.scopeIds(s)), '|', H.scopeName(s), '| startRun on other project item ->', H.startRun(s, 16512).ok);
console.log('rendered', total, 'bad', bad, 'with undefined/NaN', noUndef);
