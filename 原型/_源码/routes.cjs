// 不开浏览器，先把每条路由渲染一遍，抓出抛错的页面与堆栈。
const fs = require('fs'), vm = require('vm'), path = require('path');
const SRC = __dirname + '/src';
const ctx = { window: {}, console };
vm.createContext(ctx);
for (const f of ['core.js', 'screens-a.js', 'screens-b.js', 'screens-c.js', 'screens-d.js', 'screens-e.js']) {
  vm.runInContext(fs.readFileSync(path.join(SRC, f), 'utf8'), ctx, { filename: f });
}
const H = ctx.window.HisiUI;
const cases = [
  ['/workbench', s => { s.ui.scope = 'all'; }], ['/workbench/runs', s => { s.ui.scope = 'all'; }], ['/workbench/run/27', s => { s.ui.scope = 'all'; }],
  ['/workbench/run/26', s => { s.ui.scope = 'all'; }], ['/workbench/run/25', s => { s.ui.scope = 'all'; s.ui.runTab = 'openspec'; }], ['/workbench/run/21'], ['/workbench/run/24'],
  ['/workbench/run/25', s => { ['evidence', 'plan', 'spec', 'diff', 'tests', 'e2e', 'commit', 'log'].forEach(t => { const x = H.createState(); x.ui.route = '/workbench/run/25'; x.ui.runTab = t; H.render(x, { canvas: true }); }); }],
  ['/insight/overview'], ['/insight/architecture'], ['/insight/graph'], ['/insight/dependencies'], ['/insight/overview', s => { s.ui.scope = 'all'; }],
  ['/diagnose/reports'], ['/diagnose/report/3848924866'], ['/diagnose/report/384899100000000003'], ['/diagnose/report/384899100000000004'], ['/diagnose/report/384899100000000005'], ['/diagnose/apm'],
  ['/change/requirement'], ['/change/requirement', s => { s.ui.reqId = 's-4a2d'; s.ui.reqTab = 'phase2'; }], ['/change/requirement', s => { s.ui.reqId = 's-4b3e'; s.ui.reqTab = 'impact'; }],
  ['/change/requirement', s => { s.ui.reqId = 's-4b3e'; s.ui.reqTab = 'plan'; }], ['/change/requirement', s => { s.ui.reqId = 's-4e60'; }], ['/change/requirement', s => { s.ui.reqNew = true; }], ['/change/merge'],
  ['/admin/projects'], ['/admin/skills'], ['/admin/settings'], ['/nope'],
  ['/workbench', s => { ['project', 'inbox', 'tray', 'assistant', 'palette'].forEach(d => { const x = H.createState(); x.ui.drawer = d; H.render(x, { canvas: true }); }); }],
  ['/workbench', s => { const x = H.createState(); x.ui.drawer = 'item'; x.ui.arg = 18981; H.render(x, { canvas: true }); }],
  ['/diagnose/reports', s => { s.ui.repFilter = 'failed'; }]
];
let bad = 0, total = 0;
for (const [route, mutate] of cases) {
  const s = H.createState(); s.ui.route = route; s.ui.scope = 'java-spring-test';
  try { if (mutate) mutate(s); const html = H.render(s, { canvas: true }); total++; console.log('ok  ', route.padEnd(44), html.length); }
  catch (e) { bad++; console.log('FAIL', route, '-', e.message); console.log(String(e.stack).split('\n').slice(1, 4).join('\n')); }
}
// 推进模拟：把一条运行从启动推到完成
const s = H.createState(); s.now = Date.now();
const r = H.startRun(s, 18981); console.log('startRun ->', r.ok, r.run && r.run.id);
for (let i = 0; i < 80 && H.run(s, r.run.id).status !== 'DONE'; i++) { H.tick(s); if (H.run(s, r.run.id).status === 'WAITING_CONFIRM') H.confirmRun(s, r.run.id, 'A', false); }
console.log('after ticks ->', H.run(s, r.run.id).status, '| item', H.item(s, 18981).status, '| summary', JSON.stringify([s.summary.done, s.summary.p0, s.summary.cleared7d]));
console.log('rendered', total, 'bad', bad);
