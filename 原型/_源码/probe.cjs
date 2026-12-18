// 探针：真实指针输入逐个操作核心控件，designProbe 判断每次操作是否有可见结果、是否带过渡。
const FE = 'C:/Users/47583/projects/hisi_dev_tool v5.0/hisi-dev-tool-frontend';
const { chromium } = require(FE + '/node_modules/@playwright/test');
const fs = require('fs');
const PROBE = fs.readFileSync('C:/Users/47583/.zcode/cli/plugins/cache/zcode-plugins-official/design/0.8.0/skills/design/scripts/probe.js', 'utf8');
const URL = 'file:///C:/Users/47583/projects/hisi_dev_tool v5.0/原型/HiSi大前端-可交互原型.html';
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
  console.log((bad.length ? 'HINT ' : 'ok   ') + name.padEnd(34) + ' visible=' + c.visible + ' controlOnly=' + c.controlChangedOnly + ' animated=' + c.animated + (c.hints.length ? '  ' + c.hints.join(' | ') : ''));
  return r;
}
const click = (page, sel, nth) => async () => { const p = await centre(page, sel, nth); await page.mouse.click(p.x, p.y); };
(async () => {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  const errs = []; page.on('pageerror', e => errs.push(e.message)); page.on('console', m => { if (m.type() === 'error') errs.push(m.text()); });
  await page.goto(URL); await page.waitForTimeout(500);
  await page.evaluate(PROBE);
  await act(page, '点待办行的「自动修复」', click(page, '[data-od-id="wb-backlog"] [data-act="autofix"]', 0));
  await act(page, '点导航「项目洞察」', click(page, '.nav a[href="#/insight/overview"]'));
  await act(page, '点页签「架构健康」', click(page, '.tabs a[href="#/insight/architecture"]'));
  await act(page, '点顶栏项目范围', click(page, '.proj-switch'));
  await act(page, '选一个项目', click(page, '.drawer [data-act="scope"][data-id="java-spring-test"]'));
  await page.evaluate(() => { location.hash = '/workbench/run/26'; }); await page.waitForTimeout(300);
  await act(page, '选修复方案 B', click(page, '.opt', 1));
  await act(page, '点「确认方案并继续」', click(page, '[data-act="confirm"]'));
  await page.evaluate(() => { location.hash = '/workbench/run/27'; }); await page.waitForTimeout(300);
  await act(page, '点产物页签「证据」', click(page, '[data-act="runtab"][data-v="evidence"]'));
  await page.evaluate(() => { location.hash = '/workbench'; }); await page.waitForTimeout(300);
  await act(page, '点开一条待办看证据', click(page, '[data-od-id="wb-backlog"] .t-title', 2));
  await act(page, '点待办详情里的「忽略」', click(page, '.drawer [data-act="ignore"]'));
  await act(page, '在搜索框输入 createUser', async () => { const p = await centre(page, '#wb-q'); await page.mouse.click(p.x, p.y); await page.keyboard.type('createUser', { delay: 40 }); });
  await act(page, '点「待确认」打开中心', click(page, '.tb-btn[data-d="inbox"]'));
  await act(page, '点「运行中」打开托盘', async () => { await page.keyboard.press('Escape'); await page.waitForTimeout(250); await page.evaluate(() => designProbe.watch()); const p = await centre(page, '.tb-btn[data-d="tray"]'); await page.mouse.click(p.x, p.y); });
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
