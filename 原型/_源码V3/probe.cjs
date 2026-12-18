// 探针：真实指针输入逐个操作核心控件，designProbe 判断每次操作是否有可见结果、是否带过渡。
// V2：覆盖排队/修复、需求确认门、合入逐文件、APM 页签、项目接入页签、只读助手等新交互面。
const FE = 'C:/Users/47583/projects/hisi_dev_tool v5.0/hisi-dev-tool-frontend';
const { chromium } = require(FE + '/node_modules/@playwright/test');
const fs = require('fs');
const PROBE = fs.readFileSync('C:/Users/47583/.zcode/cli/plugins/cache/zcode-plugins-official/design/0.8.0/skills/design/scripts/probe.js', 'utf8');
const URL = process.argv[2] || 'file:///C:/Users/47583/projects/hisi_dev_tool v5.0/原型/V2 HiSi大前端-可交互原型.html';
const out = [];
async function centre(page, sel, nth) {
  const loc = page.locator(sel).nth(nth || 0);
  await loc.scrollIntoViewIfNeeded();
  await loc.evaluate(el => el.scrollIntoView({ block: 'center', inline: 'nearest' }));
  const b = await loc.boundingBox();
  return { x: b.x + b.width / 2, y: b.y + b.height / 2 };
}
async function act(page, name, fn) {
  await page.evaluate(() => designProbe.watch());
  const r = await fn();
  await page.waitForTimeout(420);
  const c = await page.evaluate(() => designProbe.changes());
  const bad = (c.hints || []).filter(h => /no result|synthetic|invisible layer|no transition|no pointer input/.test(h));
  out.push({ name, visible: c.visible, controlOnly: c.controlChangedOnly, animated: c.animated, url: c.urlChanged, hints: c.hints, bad });
  console.log((bad.length ? 'HINT ' : 'ok   ') + name.padEnd(30) + ' visible=' + c.visible + ' controlOnly=' + c.controlChangedOnly + ' animated=' + c.animated + (c.hints.length ? '  ' + c.hints.join(' | ') : ''));
  return r;
}
const click = (page, sel, nth) => async () => { const p = await centre(page, sel, nth); await page.mouse.click(p.x, p.y); };
const go = (page, h) => async () => { await page.evaluate(hash => { location.hash = hash; }, h); await page.waitForTimeout(300); };
(async () => {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  const errs = []; page.on('pageerror', e => errs.push(e.message)); page.on('console', m => { if (m.type() === 'error') errs.push(m.text()); });
  await page.goto(URL); await page.waitForTimeout(500);
  await page.evaluate(PROBE);
  // 桌面
  await act(page, '点待办行的「自动修复」', click(page, '[data-od-id="wb-backlog"] [data-act="autofix"]', 0));
  await act(page, '点导航「项目洞察」', click(page, '.nav a[href="#/insight/overview"]'));
  await act(page, '点页签「架构健康」', click(page, '.tabs a[href="#/insight/architecture"]'));
  await act(page, '点顶栏项目范围', click(page, '.proj-switch'));
  await act(page, '勾选一个项目（多选范围）', click(page, '.drawer input[data-act="scope-more"][value="java-spring-test"]'));
  await act(page, '按分组「HiSi DevTool」一键选', click(page, '.drawer [data-act="scope-group"][data-id="HiSi DevTool"]'));
  await go(page, '/workbench/run/26')();
  await act(page, '选修复方案 B', click(page, '.opt', 1));
  await act(page, '点「确认方案并继续」', click(page, '[data-act="confirm"]'));
  await go(page, '/workbench/run/27')();
  await act(page, '点产物页签「证据」', click(page, '[data-act="runtab"][data-v="evidence"]'));
  await go(page, '/workbench')();
  await act(page, '点开一条待办看证据', click(page, '[data-od-id="wb-backlog"] .t-title', 2));
  await act(page, '点待办详情里的「忽略」', click(page, '.drawer [data-act="ignore"]'));
  await act(page, '在搜索框输入 createUser', async () => { const p = await centre(page, '#wb-q'); await page.mouse.click(p.x, p.y); await page.keyboard.type('createUser', { delay: 40 }); });
  await act(page, '点「待确认」打开中心', click(page, '.tb-btn[data-d="inbox"]'));
  await act(page, '点「运行中」打开托盘', async () => { await page.keyboard.press('Escape'); await page.waitForTimeout(250); await page.evaluate(() => designProbe.watch()); const p = await centre(page, '.tb-btn[data-d="tray"]'); await page.mouse.click(p.x, p.y); });
  // V2 新增交互面
  await go(page, '/change/requirement')();
  await page.evaluate(() => { const s = window.hisiDemo.state(); const x = (window.HisiUI).session(s, 's-4c9f'); x.status = 'WAITING_HITL'; x.node = 1; x.gate = 1; window.hisiDemo.draw(); });
  await page.waitForTimeout(250);
  await act(page, '需求确认门：批准影响面', click(page, '[data-act="hitl-approve"]'));
  await act(page, '需求确认门：展开「编辑输出」', click(page, '[data-act="hitl-edit"]'));
  await act(page, '需求确认门：取消编辑', click(page, '[data-act="hitl-cancel"]'));
  await go(page, '/change/merge')();
  await act(page, '合入分析：切到第 3 个文件', click(page, '[data-act="merge-file"]', 2));
  await act(page, '合入分析：切「影响」页签', click(page, '[data-act="mergetab"][data-v="impact"]'));
  await go(page, '/diagnose/apm')();
  await act(page, 'APM：切「测试用例」页签', click(page, '[data-act="apmtab"][data-v="cases"]'));
  await go(page, '/admin/projects')();
  await act(page, '项目接入：切「远端仓库」页签', click(page, '[data-act="adtab"][data-k="projects"][data-v="remote"]'));
  await go(page, '/diagnose/search')();
  await act(page, '日志检索：点「详情」', click(page, '[data-act="drawer"][data-d="log-detail"]'));
  await act(page, '关闭日志详情', click(page, '.drawer .drawer-h button'));
  await page.evaluate(() => { const s = window.hisiDemo.state(); s.ui.scope = 'java-spring-test'; s.ui.scopeMore = []; window.hisiDemo.draw(); });
  await act(page, '打开助手', click(page, '.topbar [data-d="assistant"]'));
  await act(page, '助手：点一个推荐问题', click(page, '.drawer .chip', 0));
  await act(page, '助手：发送一个问题', async () => { const p = await centre(page, '#ask-in'); await page.mouse.click(p.x, p.y); await page.keyboard.type('createUser 还有谁在调用？', { delay: 30 }); const b = await centre(page, '.drawer [data-act="ask"]'); await page.mouse.click(b.x, b.y); });
  await act(page, '顶栏头像：打开账户菜单', async () => { await page.keyboard.press('Escape'); await page.waitForTimeout(250); await page.evaluate(() => designProbe.watch()); const p = await centre(page, '.topbar [data-d="account"]'); await page.mouse.click(p.x, p.y); });
  await ctx.close();

  const m = await browser.newContext({ viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true });
  const mp = await m.newPage();
  await mp.goto(URL); await mp.waitForTimeout(500);
  await mp.evaluate(PROBE);
  await act(mp, '390 点导航按钮', async () => { const p = await centre(mp, '.menu-btn'); await mp.tap('.menu-btn'); });
  await act(mp, '390 点导航项「问题诊断」', click(mp, '.nav a[href="#/diagnose/reports"]'));
  await act(mp, '390 点「待确认」', click(mp, '.tb-btn[data-d="inbox"]'));
  await act(mp, '390 点关闭按钮收起抽屉', click(mp, '.drawer .drawer-h button'));
  await m.close(); await browser.close();
  const flagged = out.filter(o => o.bad.length);
  console.log('\nPROBE SUMMARY: ' + (out.length - flagged.length) + '/' + out.length + ' without blocking hints' + (errs.length ? ' | page errors: ' + errs.join('; ') : ' | no page errors'));
  process.exit(flagged.length || errs.length ? 1 : 0);
})().catch(e => { console.error('SCRIPT ERROR', e); process.exit(2); });
