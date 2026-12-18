// V2 逐屏核对：每个状态整页截图（供人看）+ 核心流程用真实点击走一遍 + 桌面与窄屏的横向溢出检查。
// 用法：node verify2.cjs <原型文件路径> <截图目录> [all|shots|flows|narrow|canvas <画布文件路径>]
const fs = require('fs');
const FE = 'C:/Users/47583/projects/hisi_dev_tool v5.0/hisi-dev-tool-frontend';
const { chromium } = require(FE + '/node_modules/@playwright/test');
const URL0 = 'file:///' + process.argv[2].replace(/\\/g, '/').replace(/ /g, '%20');
const SHOTS = process.argv[3];
const only = process.argv[4] || 'all';
fs.mkdirSync(SHOTS, { recursive: true });
const results = [];
function check(ok, name, detail) { results.push({ ok: !!ok, name, detail: detail || '' }); console.log((ok ? 'PASS ' : 'FAIL ') + name + (detail ? '  — ' + detail : '')); }
const ALLERRS = [];
function watch(page, bag) {
  page.on('console', m => { if (m.type() === 'error') { bag.push('console: ' + m.text()); ALLERRS.push('console: ' + m.text().slice(0, 300)); } });
  page.on('pageerror', e => { bag.push('pageerror: ' + e.message); ALLERRS.push('pageerror: ' + e.message.slice(0, 300) + ' @ ' + String(e.stack).split('\n').slice(1, 3).join(' @ ').slice(0, 300)); });
}
const tick = (page, n) => page.evaluate(k => window.hisiDemo.tick(k), n);
const text = (page, sel) => page.evaluate(s => { const e = document.querySelector(s); return e ? e.textContent.replace(/\s+/g, ' ').trim() : null; }, sel);
const has = (page, sel) => page.evaluate(s => !!document.querySelector(s), sel);
// 把状态摆到某个状态上，再整页截图
async function shot(page, name, route, src, errs) {
  await page.evaluate(([r, code]) => {
    // 每个状态都从一份全新的示例状态出发（上一个状态改过的数据不能带过来）
    const s = window.hisiDemo.state(), fresh = (window.HisiUI).createState();
    Object.keys(s).forEach(k => { delete s[k]; }); Object.assign(s, fresh);
    Object.assign(s.ui, { route: r, drawer: null, menuOpen: false, scope: 'java-spring-test', scopeMore: [], reqId: 's-4c9f', reqTab: 'chat', runTab: 'log', reqNew: false, mergeNew: false, mergeId: 'm-31', mergeTab: 'diff', mergeFile: 0, depTab: 'dsm', apmTab: 'debug', adTab: { projects: 'projects', skills: 'skills', settings: 'general' }, hitlOpen: '', mergeReject: false, rejectOpen: false, f: { sev: '', src: '', st: '', proj: '' }, q: '', pal: '' });
    s.sessions.forEach(x => { x.status = x.id === 's-5d81' ? 'RUNNING' : x.id === 's-4c9f' ? 'WAITING_CLARIFY' : x.id === 's-4e60' ? 'FAILED' : 'DONE'; x.node = x.id === 's-5d81' ? 1 : x.id === 's-4c9f' ? 0 : x.id === 's-4e60' ? 2 : 3; x.gate = x.id === 's-5d81' ? 1 : 3; });
    if (code) (new Function('s', code))(s);
    window.hisiDemo.draw();
  }, [route, src]);
  await page.waitForTimeout(150);
  const info = await page.evaluate(() => ({ h1: (document.querySelector('h1') || {}).textContent, ox: document.documentElement.scrollWidth - window.innerWidth, junk: (document.querySelector('#app').innerText.match(/undefined|NaN|\[object Object\]/g) || []).length, pageW: document.querySelector('.page') ? document.querySelector('.page').scrollWidth - document.querySelector('.page').clientWidth : 0 }));
  check(info.ox <= 0 && info.junk === 0 && info.pageW <= 1, 'screen ' + name, 'h1=' + (info.h1 || '').trim() + ' docOverflowX=' + info.ox + ' pageOverflowX=' + info.pageW + ' junk=' + info.junk);
  const st = await page.addStyleTag({ content: GROW }); await page.waitForTimeout(60);
  await page.screenshot({ path: SHOTS + '/' + name + '.png', fullPage: true });
  await st.evaluate(e => e.remove());
}
const ALL = 's.ui.scope="all"';
const hold = (id, node) => 's.sessions.forEach(function(x){if(x.id==="' + id + '"){x.status="WAITING_HITL";x.node=' + node + ';x.gate=' + node + ';}});s.ui.reqId="' + id + '"';
const SCREENS = [
  ['01-workbench', '/workbench', ALL], ['02-runs', '/workbench/runs', ALL], ['03-run-hold', '/workbench/run/26', ALL], ['04-run-live', '/workbench/run/27', ALL],
  ['05-run-done-openspec', '/workbench/run/25', ALL + ';s.ui.runTab="openspec"'], ['06-run-done-diff', '/workbench/run/25', ALL + ';s.ui.runTab="diff"'], ['07-run-failed', '/workbench/run/21', ALL],
  ['08-run-interrupted', '/workbench/run/24', ALL], ['09-run-chat', '/workbench/run/26', ALL + ';s.ui.runTab="chat"'], ['10-agent-session', '/workbench/agent-session', ''],
  ['11-overview', '/insight/overview', ''], ['12-overview-notready', '/insight/overview', 's.ui.scope="order-center"'], ['13-arch', '/insight/architecture', ''], ['14-graph', '/insight/graph', ''],
  ['15-deps-dsm', '/insight/dependencies', ''], ['16-deps-bridges', '/insight/dependencies', 's.ui.depTab="bridges"'], ['17-deps-viol', '/insight/dependencies', 's.ui.depTab="viol"'],
  ['18-reports', '/diagnose/reports', ALL], ['19-report', '/diagnose/report/3848924866', ''], ['20-report-failed', '/diagnose/report/384899100000000005', ''],
  ['21-search', '/diagnose/search', ''], ['22-apm-debug', '/diagnose/apm', ''], ['23-apm-cases', '/diagnose/apm', 's.ui.apmTab="cases"'],
  ['24-req-clarify', '/change/requirement', ''], ['25-req-hitl-impact', '/change/requirement', hold('s-5d81', 1)], ['26-req-hitl-impact-reject', '/change/requirement', hold('s-5d81', 1) + ';s.ui.hitlOpen="reject";s.ui.hitlNote="漏了管理端"'],
  ['27-req-hitl-impl', '/change/requirement', hold('s-5d81', 2)], ['28-req-impl', '/change/requirement', 's.ui.reqId="s-4b3e";s.ui.reqTab="impl"'], ['29-req-plan', '/change/requirement', 's.ui.reqId="s-4b3e";s.ui.reqTab="techplan"'],
  ['30-req-phase2', '/change/requirement', 's.ui.reqId="s-4a2d"'], ['31-req-new', '/change/requirement', 's.ui.reqNew=true'], ['32-req-new-phase2', '/change/requirement', 's.ui.reqNew=true;s.ui.reqKind="phase2"'],
  ['33-req-failed', '/change/requirement', 's.ui.reqId="s-4e60"'],
  ['34-merge', '/change/merge', ''], ['35-merge-diff', '/change/merge', 's.ui.mergeFile=2'], ['36-merge-tests', '/change/merge', 's.ui.mergeTab="tests"'], ['37-merge-new', '/change/merge', 's.ui.mergeNew=true;s.ui.mergeMode="commit"'],
  ['38-admin-projects', '/admin/projects', ALL], ['39-admin-remote', '/admin/projects', ALL + ';s.ui.adTab.projects="remote"'], ['40-admin-groups', '/admin/projects', ALL + ';s.ui.adTab.projects="groups"'],
  ['41-admin-logs', '/admin/projects', ALL + ';s.ui.adTab.projects="logs"'], ['42-admin-schedules', '/admin/projects', ALL + ';s.ui.adTab.projects="schedules"'],
  ['43-admin-skills', '/admin/skills', ALL], ['44-admin-kits', '/admin/skills', ALL + ';s.ui.adTab.skills="kits"'], ['45-admin-prompts', '/admin/skills', ALL + ';s.ui.adTab.skills="prompts"'], ['46-admin-glossary', '/admin/skills', ALL + ';s.ui.adTab.skills="glossary"'],
  ['47-admin-settings', '/admin/settings', ALL],
  ['50-inbox', '/workbench', ALL + ';s.ui.drawer="inbox"'], ['51-tray', '/workbench', ALL + ';s.ui.drawer="tray"'], ['52-item', '/workbench', ALL + ';s.ui.drawer="item";s.ui.arg=18981'],
  ['53-item-log-unverified', '/workbench', ALL + ';s.ui.drawer="item";s.ui.arg=26930'], ['54-assistant', '/insight/graph', 's.ui.drawer="assistant"'], ['55-assistant-noproject', '/insight/graph', 's.ui.scope="all";s.ui.drawer="assistant"'],
  ['56-project', '/insight/graph', 's.ui.drawer="project"'], ['57-project-multi', '/insight/graph', 's.ui.scopeMore=["hisi-dev-tool"];s.ui.drawer="project"'],
  ['58-account', '/insight/graph', 's.ui.drawer="account"'], ['59-arch-report', '/insight/architecture', 's.ui.drawer="arch-report"'], ['60-arch-snap', '/insight/architecture', 's.ui.drawer="arch-snap"'],
  ['61-suggest', '/insight/graph', 's.ui.drawer="suggest"'], ['62-log-detail', '/diagnose/search', 's.ui.drawer="log-detail"'], ['63-rep-snap', '/diagnose/reports', ALL + ';s.ui.drawer="rep-snap";s.ui.arg="3848924866"'],
  ['64-add-project', '/admin/projects', ALL + ';s.ui.drawer="add-project"'], ['65-project-actions', '/admin/projects', ALL + ';s.ui.drawer="project-actions";s.ui.arg="hisi-dev-tool-v4"'],
  ['66-log-config', '/admin/projects', ALL + ';s.ui.drawer="log-config"'], ['67-schedule', '/admin/projects', ALL + ';s.ui.drawer="schedule-form"'], ['68-palette', '/workbench', ALL + ';s.ui.drawer="palette"'],
  ['69-workbench-empty', '/workbench', ALL + ';s.items=[];s.runs=[]'], ['70-workbench-noproject', '/workbench', ALL + ';s.projects=[];s.items=[];s.runs=[];s.reports=[];s.sessions=[];s.merges=[]'],
  ['71-multi-scope-overview', '/insight/overview', 's.ui.scopeMore=["hisi-dev-tool"]'], ['72-workbench-ignored', '/workbench', ALL + ';s.ui.f.st="IGNORED"']
];
const NARROW = ['/workbench', '/workbench/run/26', '/workbench/agent-session', '/insight/graph', '/diagnose/search', '/diagnose/apm', '/diagnose/reports', '/change/requirement', '/change/merge', '/admin/projects', '/admin/settings'];
  const GROW = '.hp{height:auto!important;min-height:100vh}.page{overflow:visible!important;min-width:0}.main{min-height:100vh;min-width:0;display:flex;flex-direction:column}.page-in{flex:1;min-width:0}' ;

async function shots(browser) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto(URL0); await page.waitForTimeout(400);
  // 截图用：让页面随内容增长，整页截图才看得到底部
  for (const [name, route, src] of SCREENS) await shot(page, name, route, src, errs);
  check(errs.length === 0, 'shots: no console/page errors', errs.slice(0, 5).join(' | '));
  await ctx.close();
}

async function flows(browser) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto(URL0); await page.waitForTimeout(400);
  if (!await page.evaluate(() => !!window.hisiDemo)) { check(false, 'prototype loaded', URL0 + ' | title=' + await page.title() + ' | HisiUI=' + await page.evaluate(() => typeof window.HisiUI) + ' | body=' + await page.evaluate(() => document.body.innerHTML.length) + ' | errs=' + errs.join(' ; ')); return; }
  const reset = async () => { await page.evaluate(() => { const d = window.hisiDemo; const s = d.state(); const n = (window.HisiUI).createState(); Object.keys(s).forEach(k => { delete s[k]; }); Object.assign(s, n); s.ui.scope = 'all'; s.ui.reqId = 's-4c9f'; location.hash = '/workbench'; d.draw(); }); await page.waitForTimeout(80); };
  const toast = () => text(page, '.toast');
  const runStatus = id => page.evaluate(i => { const r = (window.HisiUI).run(window.hisiDemo.state(), i); return r ? r.status : null; }, id);

  // F1 在途已满 → 排队 → 前面的做完 → 自动开始 → 等你选方案 → 驳回必填 → 确认 → 完成
  await reset();
  const next = await page.evaluate(() => Math.max.apply(null, window.hisiDemo.state().runs.map(r => r.id)) + 1);
  await page.click('[data-act="autofix"][data-id="18981"]');
  await page.waitForTimeout(120);
  check(/排队/.test((await toast()) || ''), 'F1a 在途已满时点自动修复 → 提示排队而不是报错', await toast());
  check(await runStatus(next) === 'QUEUED', 'F1b 新运行进入排队', String(await runStatus(next)));
  check(/排队中/.test((await text(page, 'tr:has([data-id="18981"]) .c-status')) || ''), 'F1c 待办行显示排队中', await text(page, 'tr:has([data-id="18981"]) .c-status'));
  for (let i = 0; i < 60 && (await runStatus(27)) !== 'DONE'; i++) await tick(page, 5);
  check(await runStatus(next) === 'RUNNING', 'F1d #27 做完后，排队的运行自动开始', String(await runStatus(next)));
  const id = next;
  for (let i = 0; i < 40 && (await runStatus(id)) !== 'WAITING_CONFIRM'; i++) await tick(page, 5);
  await page.click('a[href="#/workbench/run/' + id + '"]'); await page.waitForTimeout(120);
  check(await has(page, '[data-od-id="run-gate"]') && await has(page, '[data-od-id="run-gate-evidence"]'), 'F1e 等你选方案：方案与证据同屏');
  await page.click('[data-act="reject-open"]'); await page.waitForTimeout(60);
  await page.click('[data-act="reject-send"][data-id="' + id + '"]'); await page.waitForTimeout(80);
  check(/先写一句驳回理由/.test(await toast() || ''), 'F1f 驳回必须写理由', await toast());
  await page.fill('#reject-note', '不想动 Controller 层'); await page.click('[data-act="reject-send"][data-id="' + id + '"]');
  for (let i = 0; i < 40 && (await runStatus(id)) !== 'WAITING_CONFIRM'; i++) await tick(page, 5);
  check(/你上一轮的意见：不想动 Controller 层/.test(await text(page, '[data-od-id="run-gate"]') || ''), 'F1g 驳回后带着意见重新给方案');
  await page.click('[data-act="confirm"][data-id="' + id + '"]');
  for (let i = 0; i < 200 && (await runStatus(id)) !== 'DONE'; i++) await tick(page, 5);
  check(/已提交到修复分支/.test(await text(page, '[data-od-id="run-status"]') || ''), 'F1h 确认后一路跑到提交', await text(page, '[data-od-id="run-status"]'));
  check(await has(page, '[data-act="ship-merge"]'), 'F1i 完成后有下一步：发起合入分析');
  await page.click('[data-act="runtab"][data-v="diff"]'); await page.waitForTimeout(80);
  check(/逐行|@GetMapping|UserServiceImpl/.test(await text(page, '[data-od-id="run-panel"]') || ''), 'F1j 已完成的运行能看逐行 diff', '');
  await page.click('[data-act="runtab"][data-v="chat"]'); await page.fill('#run-in', '为什么选 A'); await page.click('[data-act="run-ask"]'); await page.waitForTimeout(80);
  check(/为什么选 A/.test(await text(page, '[data-od-id="run-panel"]') || ''), 'F1k 运行里的对话页签可以提问');
  await page.click('[data-act="ship-merge"][data-id="' + id + '"]'); await page.waitForTimeout(150);
  check(/已为你填好/.test(await text(page, '#app') || '') && await has(page, '[data-act="merge-start"]'), 'F1l 发起合入分析 → 新建表单已带入修复分支');

  // F2 中断的运行：继续
  await reset();
  await page.evaluate(() => { location.hash = '/workbench/run/24'; }); await page.waitForTimeout(120);
  check(/后端重启时中断/.test(await text(page, '[data-od-id="run-status"]') || ''), 'F2a 中断的运行有明确状态', await text(page, '[data-od-id="run-status"]'));
  await page.click('[data-act="resume"][data-id="24"]'); await page.waitForTimeout(80);
  check(/在途修复已满/.test(await toast() || ''), 'F2b 在途已满时不能继续，说明原因', await toast());
  await page.evaluate(() => { location.hash = '/workbench/runs'; }); await page.waitForTimeout(100);
  await page.click('[data-act="abort"][data-id="27"]'); await page.waitForTimeout(80);
  await page.click('[data-act="resume"][data-id="24"]'); await page.waitForTimeout(80);
  check(await runStatus(24) === 'RUNNING', 'F2c 腾出名额后可以从原阶段继续', String(await runStatus(24)));

  // F3 需求分析：开放文本澄清 → 确认影响面 → 驳回重跑 → 批准 → 确认实现方案（编辑输出）→ 完成 → 生成技术方案
  await reset();
  await page.evaluate(() => { location.hash = '/change/requirement'; }); await page.waitForTimeout(120);
  check((await page.locator('textarea[data-act="req-ans"]').count()) === 2 && (await page.locator('input[type=radio][data-act="req-ans"]').count()) === 0, 'F3a 澄清问题是开放文本，没有选项');
  await page.fill('#req-ans-0', '不再显示'); await page.click('[data-act="req-ans-go"]'); await page.waitForTimeout(80);
  check(/算完会停下来等你确认/.test(await toast() || ''), 'F3b 提交回答后说明会停下等确认', await toast());
  const sess = () => page.evaluate(() => { const x = (window.HisiUI).session(window.hisiDemo.state(), 's-4c9f'); return x.status + '/' + x.node + '/' + (x.gate || 0); });
  for (let i = 0; i < 20 && !(await sess()).startsWith('WAITING_HITL'); i++) await tick(page, 2);
  check((await sess()) === 'WAITING_HITL/1/1', 'F3c 影响面算完停在确认门', await sess());
  check(/确认影响面的输出/.test(await text(page, '[data-od-id="req-panel"]') || ''), 'F3d 确认门上直接展示影响面', '');
  await page.click('[data-act="hitl-reject-open"]'); await page.click('[data-act="hitl-reject-send"][data-id="s-4c9f"]'); await page.waitForTimeout(60);
  check(/先写一句驳回理由/.test(await toast() || ''), 'F3e 节点驳回必须写理由', await toast());
  await page.fill('#hitl-note', '漏了管理端的查询入口'); await page.click('[data-act="hitl-reject-send"][data-id="s-4c9f"]');
  for (let i = 0; i < 20 && !(await sess()).startsWith('WAITING_HITL'); i++) await tick(page, 2);
  check((await sess()) === 'WAITING_HITL/1/1' && /带着你的意见重跑过 1 次/.test(await text(page, '[data-od-id="req-main"] .card-sub') || ''), 'F3f 驳回后同一节点重跑，并记下意见', await sess());
  await page.click('[data-act="hitl-approve"][data-id="s-4c9f"]');
  for (let i = 0; i < 20 && !(await sess()).startsWith('WAITING_HITL'); i++) await tick(page, 2);
  check((await sess()) === 'WAITING_HITL/2/2', 'F3g 批准影响面后，实现方案算完再停一次', await sess());
  await page.click('[data-act="hitl-edit"]'); await page.waitForTimeout(60);
  check(await has(page, '#hitl-json'), 'F3h 可以直接编辑节点输出');
  await page.click('[data-act="hitl-save"][data-id="s-4c9f"]');
  for (let i = 0; i < 20 && !(await sess()).startsWith('DONE'); i++) await tick(page, 2);
  check((await sess()) === 'DONE/3/3', 'F3i 批准实现方案后验证并完成', await sess());
  check(await has(page, '[data-od-id="req-main"] [data-act="req-plan"]'), 'F3j 技术方案不会自动生成，要单独点（完成后页头就有入口）', '');
  await page.click('[data-act="reqtab"][data-v="techplan"]'); await page.waitForTimeout(80);
  check(await has(page, '[data-od-id="req-panel"] [data-act="req-plan"]'), 'F3j2 技术方案页签始终可进，里面是生成按钮', '');
  await page.click('[data-act="req-plan"]'); await page.waitForTimeout(80);
  check(/待改方法明细/.test(await text(page, '[data-od-id="req-panel"]') || ''), 'F3k 生成后展示技术方案', '');

  // F4 合入：新建 → 确认 → 历史
  await reset();
  await page.evaluate(() => { location.hash = '/change/merge'; }); await page.waitForTimeout(120);
  await page.click('[data-act="merge-file"][data-v="2"]'); await page.waitForTimeout(60);
  check(/UserServiceImpl\.java/.test(await text(page, '.diff') ? await page.evaluate(() => document.querySelector('.diff').previousElementSibling.textContent) : '') , 'F4a 逐文件 Diff 可切换', '');
  await page.click('[data-act="merge-reject-open"]'); await page.waitForTimeout(60);
  await page.click('[data-act="merge-reject-send"][data-id="m-31"]'); await page.waitForTimeout(60);
  check(/先写一句驳回理由/.test(await toast() || ''), 'F4b 合入驳回必须写理由', await toast());
  await page.click('[data-act="merge-confirm"][data-id="m-31"]'); await page.waitForTimeout(80);
  check(/你已确认/.test(await text(page, '[data-od-id="merge-main"]') || ''), 'F4c 确认结论');
  await page.click('[data-act="merge-new"]'); await page.waitForTimeout(80);
  await page.selectOption('#merge-src', 'feature/order-export'); await page.selectOption('#merge-target', 'release/1.2');
  await page.click('[data-act="merge-start"]'); await page.waitForTimeout(100);
  check(/order-export/.test(await text(page, '[data-od-id="merge-main"] .card-h') || '') && /结论等你确认/.test(await text(page, '[data-od-id="merge-main"]') || ''), 'F4d 新建合入分析：按分支，结论待确认', await text(page, '[data-od-id="merge-main"] .card-h'));
  await page.click('[data-act="merge-go"][data-id="m-30"]'); await page.waitForTimeout(80);
  check(/你已确认/.test(await text(page, '[data-od-id="merge-main"]') || ''), 'F4e 点历史行可以回看');

  // F5 报告：项目筛选、删除、快照、日志接入配置
  await reset();
  await page.evaluate(() => { location.hash = '/diagnose/reports'; }); await page.waitForTimeout(120);
  const rows0 = await page.locator('[data-od-id="dg-table"] tbody tr').count();
  await page.selectOption('select[data-f="repProj"]', 'hisi-dev-tool'); await page.waitForTimeout(80);
  check((await page.locator('[data-od-id="dg-table"] tbody tr').count()) === 2 && rows0 === 8, 'F5a 报告列表可以按项目筛选', rows0 + ' → ' + await page.locator('[data-od-id="dg-table"] tbody tr').count());
  await page.selectOption('select[data-f="repProj"]', ''); await page.waitForTimeout(60);
  await page.click('[data-act="drawer"][data-d="rep-snap"]'); await page.waitForTimeout(80);
  check(/分析时的日志快照/.test(await text(page, '.drawer-h') || ''), 'F5b 报告快照');
  await page.click('.drawer [data-act="close"]'); await page.waitForTimeout(60);
  await page.click('[data-act="rep-del"][data-id="384899200000000002"]'); await page.waitForTimeout(80);
  check((await page.locator('[data-od-id="dg-table"] tbody tr').count()) === 7, 'F5c 删除报告');
  await page.click('[data-act="logs-config"]'); await page.waitForTimeout(150);
  check(/日志接入/.test(await text(page, '.tab[aria-selected="true"]') || '') && await has(page, '[data-od-id="ad-logs"]'), 'F5d「日志接入配置」落到项目接入的日志接入页签');

  // F6 多项目范围
  await reset();
  await page.click('.proj-switch'); await page.waitForTimeout(80);
  await page.check('input[data-act="scope-more"][value="java-spring-test"]'); await page.check('input[data-act="scope-more"][value="hisi-dev-tool"]'); await page.waitForTimeout(80);
  check(/2 个项目/.test(await text(page, '.proj-switch') || ''), 'F6a 顶栏显示选了几个项目', await text(page, '.proj-switch'));
  check((await page.locator('[data-od-id="wb-backlog"] tbody tr').count()) === 10, 'F6b 待办表按选中的范围过滤（两个项目共 10 条）', String(await page.locator('[data-od-id="wb-backlog"] tbody tr').count()));
  await page.click('.drawer [data-act="close"]'); await page.waitForTimeout(60);
  await page.evaluate(() => { location.hash = '/insight/overview'; }); await page.waitForTimeout(120);
  check(await has(page, 'select[data-act="scope-lead"]'), 'F6c 多项目时洞察页有「在看」切换');
  await page.selectOption('select[data-act="scope-lead"]', 'hisi-dev-tool'); await page.waitForTimeout(80);
  check(/64/.test(await text(page, '[data-od-id="ov-health"]') || ''), 'F6d 切换后看另一个项目（健康分随之变化）', await text(page, '[data-od-id="ov-health"]'));

  // F7 忽略 → 撤销
  await reset();
  await page.evaluate(() => { const s = window.hisiDemo.state(); s.ui.f.st = 'IGNORED'; window.hisiDemo.draw(); }); await page.waitForTimeout(80);
  check((await page.locator('[data-od-id="wb-backlog"] tbody tr').count()) === 1 && await has(page, '[data-act="restore"]'), 'F7a 已忽略的待办可以按状态筛出来并恢复');
  await page.evaluate(() => { const s = window.hisiDemo.state(); s.ui.f.st = ''; window.hisiDemo.draw(); }); await page.waitForTimeout(80);
  await page.click('[data-act="drawer"][data-d="item"][data-id="16512"]'); await page.waitForTimeout(80);
  const p0 = await page.evaluate(() => window.hisiDemo.state().summary.p0);
  await page.click('[data-act="ignore"][data-id="16512"]'); await page.waitForTimeout(80);
  check(/已忽略/.test(await toast() || '') && await has(page, '.toast [data-act="restore"]'), 'F7b 忽略后可撤销', await toast());
  check((await page.evaluate(() => window.hisiDemo.state().summary.p0)) === p0 - 1, 'F7c 忽略后余额减一');
  await page.click('.toast [data-act="restore"]'); await page.waitForTimeout(80);
  check((await page.evaluate(() => window.hisiDemo.state().summary.p0)) === p0, 'F7d 撤销后余额恢复');

  // F8 助手：只读、要先选项目
  await reset();
  await page.click('[data-d="assistant"][data-act="drawer"] >> nth=0'); await page.waitForTimeout(100);
  check(await has(page, '.drawer') && /先在顶栏选一个项目/.test(await text(page, '.drawer-b') || ''), 'F8a 没选项目时说明要先选', '');
  check(!/立成待办|带着当前页面/.test(await text(page, '.drawer') || ''), 'F8b 助手不再声称能立待办或带页面上下文', '');
  await page.click('.drawer [data-act="close"]'); await page.waitForTimeout(60);
  await page.evaluate(() => { const s = window.hisiDemo.state(); s.ui.scope = 'java-spring-test'; s.ui.scopeMore = []; s.ui.drawer = null; window.hisiDemo.draw(); }); await page.waitForTimeout(60);
  await page.click('.topbar [data-d="assistant"]'); await page.waitForTimeout(100);
  const n0 = await page.locator('.drawer .msg').count();
  check(n0 >= 2, 'F8c 选了项目后能看到带出处的问答', String(n0));
  await page.click('.drawer .chip >> nth=0'); await page.waitForTimeout(80);
  check((await page.locator('.drawer .msg').count()) === n0 + 2 && /只读问答/.test(await text(page, '.drawer-h') || ''), 'F8d 可以继续提问，并标明只读', '');

  // F9 重新分析（排队中的报告也能重排，防呆几秒）
  await reset();
  await page.evaluate(() => { location.hash = '/diagnose/reports'; }); await page.waitForTimeout(120);
  await page.click('[data-act="reanalyze"][data-id="384899100000000003"]'); await page.waitForTimeout(100);
  check(await page.evaluate(() => document.querySelector('[data-act="reanalyze"][data-id="384899100000000003"]') === null || document.querySelector('.btn.busy') !== null), 'F9a 重新分析后按钮短暂置灰');

  // F10 各处页签与账户菜单
  await reset();
  await page.evaluate(() => { const s = window.hisiDemo.state(); s.ui.scope = 'java-spring-test'; window.hisiDemo.draw(); });
  await page.evaluate(() => { location.hash = '/diagnose/apm'; }); await page.waitForTimeout(100);
  await page.click('[data-act="apmtab"][data-v="cases"]'); await page.waitForTimeout(80);
  check(await has(page, '[data-od-id="apm-cases"]'), 'F10a APM 测试用例页签');
  await page.evaluate(() => { location.hash = '/insight/dependencies'; }); await page.waitForTimeout(100);
  await page.click('[data-act="deptab"][data-v="viol"]'); await page.waitForTimeout(80);
  check(await has(page, '[data-od-id="dep-viol"]') && await has(page, '[data-od-id="dep-cycle"]'), 'F10b 依赖关系：违规与循环');
  await page.click('.topbar [data-d="account"]'); await page.waitForTimeout(80);
  check(/管理员 · 可以启动修复/.test(await text(page, '.drawer-h') || ''), 'F10c 头像菜单说明角色能做什么', '');
  await page.keyboard.press('Control+k'); await page.waitForTimeout(80);
  const pages = await page.locator('#pal-list a').count();
  check(pages === 9, 'F10d Ctrl K 搜到页面', String(pages));

  check(errs.length === 0, 'flows: no console/page errors', errs.slice(0, 6).join(' | '));
  await ctx.close();
}

async function narrow(browser) {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto(URL0); await page.waitForTimeout(400);
  for (const r of NARROW) {
    await page.evaluate(h => { const s = window.hisiDemo.state(); s.ui.route = h; s.ui.drawer = null; s.ui.scope = 'java-spring-test'; window.hisiDemo.draw(); }, r);
    await page.waitForTimeout(120);
    const ox = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    const pw = await page.evaluate(() => { const p = document.querySelector('.page'); return p ? p.scrollWidth - p.clientWidth : 0; });
    check(ox <= 0 && pw <= 1, 'narrow ' + r, 'docOverflowX=' + ox + ' pageOverflowX=' + pw);
    if (['/workbench', '/change/requirement', '/diagnose/search', '/workbench/agent-session'].indexOf(r) >= 0) await page.screenshot({ path: SHOTS + '/narrow' + r.replace(/\//g, '-') + '.png', fullPage: true });
  }
  await page.click('[data-act="menu"]'); await page.waitForTimeout(120);
  check(await has(page, '.hp.menu-open'), 'narrow 导航抽屉可打开');
  await page.screenshot({ path: SHOTS + '/narrow-menu.png' });
  check(errs.length === 0, 'narrow: no console/page errors', errs.slice(0, 5).join(' | '));
  await ctx.close();
}

async function canvas(browser, file) {
  const ctx = await browser.newContext({ viewport: { width: 1600, height: 1000 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto('file:///' + file.replace(/\\/g, '/').replace(/ /g, '%20')); await page.waitForTimeout(1500);
  const info = await page.evaluate(() => {
    const els = Array.from(document.querySelectorAll('.canvas-el')).filter(e => e.querySelector('.design-page'));
    return { pages: els.length, clipped: els.filter(e => { const b = e.querySelector('.page-content'); return b.scrollHeight - b.clientHeight > 2; }).map(e => e.querySelector('.page-label').textContent), junk: els.filter(e => /undefined|NaN|\[object Object\]/.test(e.querySelector('.design-page').innerText)).map(e => e.querySelector('.page-label').textContent), wide: els.filter(e => e.querySelector('.design-page').scrollWidth - e.querySelector('.design-page').clientWidth > 2).length };
  });
  check(info.pages === 48, 'canvas 48 页画板', String(info.pages));
  check(info.clipped.length === 0, 'canvas 没有画板内容被裁掉', info.clipped.join(', '));
  check(info.junk.length === 0, 'canvas 没有 undefined / NaN', info.junk.join(', '));
  check(info.wide === 0, 'canvas 没有画板横向溢出', String(info.wide));
  const labels = await page.evaluate(() => Array.from(document.querySelectorAll('.canvas-el')).filter(e => e.querySelector('.design-page')).map(e => e.querySelector('.page-label').textContent));
  const pick = (process.argv[6] || '').split(',').filter(Boolean);
  for (const n of pick) {
    const el = await page.locator('.canvas-el', { has: page.locator('.page-label', { hasText: n }) }).first();
    await el.scrollIntoViewIfNeeded(); await el.screenshot({ path: SHOTS + '/canvas-' + n + '.png' });
  }
  check(errs.length === 0, 'canvas: no console/page errors', errs.slice(0, 5).join(' | '));
  console.log('labels:', labels.join(' | '));
  await ctx.close();
}

(async () => {
  const browser = await chromium.launch();
  try {
    if (only === 'all' || only === 'shots') await shots(browser);
    if (only === 'all' || only === 'flows') await flows(browser);
    if (only === 'all' || only === 'narrow') await narrow(browser);
    if (only === 'canvas') await canvas(browser, process.argv[5]);
  } catch (e) { if (ALLERRS.length) console.log('PAGE ERRORS:\n  ' + ALLERRS.slice(0, 12).join('\n  ')); check(false, 'script crashed', e.message + '\n' + String(e.stack).split('\n').filter(l => /verify2\.cjs/.test(l)).slice(0, 3).join('\n')); }
  await browser.close();
  const bad = results.filter(r => !r.ok);
  console.log('\n' + (results.length - bad.length) + '/' + results.length + ' passed' + (bad.length ? ' — failed: ' + bad.map(b => b.name).join('; ') : ''));
  process.exit(bad.length ? 1 : 0);
})();
