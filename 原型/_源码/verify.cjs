// 逐屏核对：概览拼图（每屏截图）+ 核心流程端到端操作 + 多宽度溢出检查。
const fs = require('fs');
const FE = 'C:/Users/47583/projects/hisi_dev_tool v5.0/hisi-dev-tool-frontend';
const { chromium } = require(FE + '/node_modules/@playwright/test');
const URL = 'file:///C:/Users/47583/projects/hisi_dev_tool v5.0/原型/HiSi大前端-可交互原型.html';
const SHOTS = 'C:/Users/47583/AppData/Local/Temp/hisi_kb/design/shots';
const only = process.argv[2] || 'all';
const results = [];
function check(ok, name, detail) { results.push({ ok: !!ok, name, detail: detail || '' }); console.log((ok ? 'PASS ' : 'FAIL ') + name + (detail ? '  — ' + detail : '')); }
const go = (page, hash) => page.evaluate(h => { location.hash = h; }, hash);
const state = page => page.evaluate(() => JSON.parse(JSON.stringify(window.hisiDemo.state())));
const tick = (page, n) => page.evaluate(k => window.hisiDemo.tick(k), n);
function watch(page, bag) {
  page.on('console', m => { if (m.type() === 'error') bag.push('console: ' + m.text()); });
  page.on('pageerror', e => bag.push('pageerror: ' + e.message));
  page.on('requestfailed', r => bag.push('requestfailed: ' + r.url()));
}
async function overflowX(page) { return page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth); }

async function overview(browser) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 1400 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto(URL); await page.waitForTimeout(500);
  await page.evaluate(() => { window.hisiDemo.state().ui.scope = 'java-spring-test'; });
  const list = [
    ['01-workbench', '/workbench', "s.ui.scope='all'"], ['02-runs', '/workbench/runs', ''], ['03-run-hold', '/workbench/run/26', ''],
    ['04-run-live', '/workbench/run/27', ''], ['05-run-done-openspec', '/workbench/run/25', "s.ui.runTab='openspec'"], ['06-run-failed', '/workbench/run/21', ''],
    ['07-insight-overview', '/insight/overview', ''], ['08-insight-arch', '/insight/architecture', ''], ['09-insight-graph', '/insight/graph', ''], ['10-insight-deps', '/insight/dependencies', ''],
    ['11-diagnose-reports', '/diagnose/reports', ''], ['12-report', '/diagnose/report/3848924866', ''], ['13-report-pending', '/diagnose/report/384899100000000003', ''], ['14-apm', '/diagnose/apm', ''],
    ['15-req-clarify', '/change/requirement', ''], ['16-req-phase2', '/change/requirement', "s.ui.reqId='s-4a2d';s.ui.reqTab='phase2'"], ['17-req-impact', '/change/requirement', "s.ui.reqId='s-4b3e';s.ui.reqTab='impact'"], ['18-merge', '/change/merge', ''],
    ['19-admin-projects', '/admin/projects', ''], ['20-admin-skills', '/admin/skills', ''], ['21-admin-settings', '/admin/settings', ''],
    ['22-inbox', '/workbench', "s.ui.scope='all';s.ui.drawer='inbox'"], ['23-tray', '/workbench', "s.ui.scope='all';s.ui.drawer='tray'"],
    ['24-item', '/workbench', "s.ui.scope='all';s.ui.drawer='item';s.ui.arg=27002"], ['25-assistant', '/diagnose/report/3848924866', "s.ui.drawer='assistant'"],
    ['26-noproject', '/insight/overview', "s.ui.scope='all'"], ['27-palette', '/workbench', "s.ui.scope='all';s.ui.drawer='palette';s.ui.pal='修复'"]
  ];
  const shots = [];
  for (const [name, route, m] of list) {
    await page.evaluate(([r, src]) => { const s = window.hisiDemo.state(); s.ui.route = r; s.ui.drawer = null; s.ui.scope = 'java-spring-test'; s.ui.reqId = 's-4c9f'; s.ui.reqTab = 'chat'; s.ui.runTab = 'log'; if (src) (new Function('s', src))(s); window.hisiDemo.draw(); }, [route, m || '']);
    await page.waitForTimeout(120);
    const info = await page.evaluate(() => ({ h1: document.querySelector('h1') ? document.querySelector('h1').textContent.trim() : null, ox: document.documentElement.scrollWidth - window.innerWidth, hp: document.querySelectorAll('.hp').length }));
    check(info.hp === 1 && info.ox <= 0 && !!info.h1, 'screen ' + name, 'h1=' + info.h1 + ' overflowX=' + info.ox);
    const buf = await page.screenshot();
    fs.writeFileSync(SHOTS + '/' + name + '.png', buf);
    shots.push('data:image/png;base64,' + buf.toString('base64'));
  }
  check(errs.length === 0, 'overview: no console/page errors', errs.slice(0, 5).join(' | '));
  // 拼成 3 张概览图，每张 3 列 × 3 行，便于整体查看
  const sheet = await ctx.newPage();
  for (let k = 0; k * 9 < shots.length; k++) {
    const part = shots.slice(k * 9, k * 9 + 9);
    await sheet.setContent('<canvas id="c"></canvas>');
    const data = await sheet.evaluate(async urls => { const c = document.getElementById('c'); const w = 720, h = 700, cols = 3; c.width = cols * w; c.height = Math.ceil(urls.length / cols) * h; const x = c.getContext('2d'); x.fillStyle = '#888'; x.fillRect(0, 0, c.width, c.height); for (let i = 0; i < urls.length; i++) { const im = new Image(); await new Promise(r => { im.onload = r; im.src = urls[i]; }); x.drawImage(im, (i % cols) * w, Math.floor(i / cols) * h, w, h); } return c.toDataURL('image/png'); }, part);
    fs.writeFileSync(SHOTS + '/sheet-' + (k + 1) + '.png', Buffer.from(data.split(',')[1], 'base64'));
  }
  await ctx.close();
}

async function flows(browser) {
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage(); const errs = []; watch(page, errs);
  await page.goto(URL); await page.waitForTimeout(400);
  const h1 = () => page.evaluate(() => document.querySelector('h1').textContent.trim());
  const runCount = () => page.evaluate(() => { const b = document.querySelector('.tb-btn[data-d="tray"] .count'); return b ? b.textContent.trim() : '0'; });
  const inboxCount = () => page.evaluate(() => document.querySelector('.tb-btn[data-d="inbox"] .count').textContent.trim());

  // F1 修复流：待办 → 启动 → 等你选方案 → 确认 → 推进到完成
  const tray0 = await runCount();
  await page.click('[data-act="autofix"][data-id="18981"]');
  let st = await state(page); const rid = st.runs[0].id;
  check(st.runs[0].status === 'RUNNING' && (await page.locator('.toast').innerText()).indexOf('#' + rid) >= 0, 'F1a 启动修复后出现提示并在后台运行', 'run #' + rid);
  check(Number(await runCount()) === Number(tray0) + 1, 'F1b 顶栏「运行中」+1', tray0 + ' → ' + await runCount());
  check((await page.locator('tr:has-text("createUser 存在 email")').innerText()).indexOf('代码实证') >= 0, 'F1c 待办行变为修复中并显示当前阶段');
  await tick(page, 6); st = await state(page);
  const run = st.runs.find(r => r.id === rid);
  check(run.status === 'WAITING_CONFIRM' && st.items.find(i => i.id === 18981).status === 'WAITING', 'F1d 推进到方案确认门并停住', run.status);
  check((await inboxCount()) === '4', 'F1e 顶栏「待确认」+1', await inboxCount());
  await go(page, '/workbench/run/' + rid); await page.waitForTimeout(150);
  check((await h1()) === '修复运行 #' + rid && await page.locator('.opt').count() === 2, 'F1f 运行详情给出两个方案');
  await page.locator('.opt').nth(1).click();
  await page.click('[data-act="confirm"]');
  st = await state(page);
  check(st.runs.find(r => r.id === rid).opt === 'B' && st.runs.find(r => r.id === rid).status === 'RUNNING', 'F1g 选方案 B 并确认后继续');
  await tick(page, 45); st = await state(page);
  check(st.runs.find(r => r.id === rid).status === 'DONE' && st.items.find(i => i.id === 18981).status === 'DONE', 'F1h 一路推进到已完成并提交');
  check((await page.locator('[data-od-id="run-status"]').innerText()).indexOf('已完成并提交') >= 0, 'F1i 详情页显示已提交');
  await go(page, '/workbench'); await page.waitForTimeout(150);
  check(await page.locator('tr:has-text("createUser 存在 email") .st-done').count() === 1, 'F1j 回到工作台，该待办已清零');

  // F2 诊断 → 修复：没有待办的报告直接发起
  await go(page, '/diagnose/report/384899200000000002'); await page.waitForTimeout(150);
  const items0 = (await state(page)).items.length;
  await page.click('[data-act="fix-report"]');
  await page.waitForTimeout(200); st = await state(page);
  check(/^修复运行 #\d+$/.test(await h1()) && st.items.length === items0 + 1 && st.runs[0].itemId === st.items[0].id, 'F2 报告详情发起修复：自动立待办并进入运行详情', 'run #' + st.runs[0].id);

  // F3 排队中的报告可重新分析：首次点击置灰几秒，然后进入分析中
  await go(page, '/diagnose/reports'); await page.waitForTimeout(150);
  const btn = page.locator('[data-act="reanalyze"][data-id="384899100000000003"]');
  check(await btn.isEnabled(), 'F3a 排队中的报告「重新分析」可点');
  await btn.click();
  check(await btn.isDisabled(), 'F3b 点击后立刻置灰，防连点');
  await page.waitForTimeout(3800); st = await state(page);
  check(st.reports.find(p => p.id === '384899100000000003').status === 'processing', 'F3c 置灰后状态变为分析中');
  check(await page.locator('tr:has-text("384899100000000003")').count() === 0 || await page.locator('.tbl tr', { has: page.locator('.st-run', { hasText: '分析中' }) }).locator('button:has-text("重新分析")').first().isDisabled(), 'F3d 分析中的报告禁止重排');

  // F4 需求分析：回答澄清 → 产物生成
  await go(page, '/change/requirement'); await page.waitForTimeout(150);
  check(await page.locator('.q').count() === 2, 'F4a 需求分析停在 2 个澄清问题');
  await page.click('[data-act="req-ans-go"]');
  check((await page.locator('.tab[aria-selected="true"]').innerText()).trim() === '影响图谱' && (await page.locator('[data-od-id="req-panel"]').innerText()).indexOf('要改的方法') >= 0, 'F4b 提交回答后切到影响图谱');
  await page.click('[data-act="req-new"]');
  await page.fill('#req-raw', '订单导出接口增加按状态筛选，并限制单次最多一万条。');
  await page.click('[data-act="req-start"]'); st = await state(page);
  check(st.sessions[0].status === 'RUNNING' && st.ui.reqId === st.sessions[0].id, 'F4c 新建分析后开始运行');
  await tick(page, 10);
  check(await page.locator('.q').count() === 2, 'F4d 运行片刻后带着 2 个澄清问题回来找你');

  // F5 合入分析：确认结论
  await go(page, '/change/merge'); await page.waitForTimeout(150);
  await page.click('[data-act="merge-confirm"]');
  check((await page.locator('[data-od-id="merge-main"]').innerText()).indexOf('你已确认') >= 0, 'F5 合入结论确认后解锁导出');

  // F6 搜索跳转
  await page.keyboard.press('Control+k'); await page.waitForTimeout(150);
  check(await page.locator('#pal-in').evaluate(el => el === document.activeElement), 'F6a Ctrl K 打开搜索并聚焦输入框');
  await page.fill('#pal-in', '依赖'); await page.waitForTimeout(150);
  check(await page.locator('#pal-list a').count() >= 1, 'F6b 输入后出现匹配项');
  await page.keyboard.press('Enter'); await page.waitForTimeout(200);
  check((await page.evaluate(() => location.hash)).indexOf('/insight/dependencies') >= 0, 'F6c 回车跳到依赖关系');

  // F7 项目范围：非阻塞选择
  await page.click('.proj-switch'); await page.waitForTimeout(120);
  check((await page.locator('.drawer .sec').innerText()).trim() === '项目范围', 'F7a 顶栏打开项目范围');
  await page.click('.drawer [data-act="scope"][data-id="java-spring-test"]'); await page.waitForTimeout(150);
  st = await state(page);
  check(st.ui.scope === 'java-spring-test' && await page.locator('.drawer').count() === 0, 'F7b 选中后立即生效并收起');
  check((await page.locator('[data-od-id="dep-dsm"]').count()) === 1, 'F7c 依赖关系页从「先选项目」变为矩阵');
  await go(page, '/workbench'); await page.waitForTimeout(150);
  await page.click('.proj-switch'); await page.waitForTimeout(120);
  await page.click('.drawer [data-act="scope"][data-id="all"]'); await page.waitForTimeout(150);
  await go(page, '/insight/overview'); await page.waitForTimeout(150);
  check((await page.locator('[data-od-id="pick-project"]').count()) === 1 && (await h1()) === '项目洞察', 'F7d 未选项目时页内引导，不拦路');

  // F8 待确认中心 → 直达确认门
  await page.click('.tb-btn[data-d="inbox"]'); await page.waitForTimeout(120);
  const n = await page.locator('.drawer a.li').count();
  await page.locator('.drawer a.li').first().click(); await page.waitForTimeout(300);
  check(n >= 1 && /\/workbench\/run\/\d+/.test(await page.evaluate(() => location.hash)) && await page.locator('.opt').count() === 2, 'F8 待确认中心直达方案确认', 'items=' + n);

  // F9 运行托盘
  await page.click('.tb-btn[data-d="tray"]'); await page.waitForTimeout(120);
  check(await page.locator('.drawer a.li').count() >= 3, 'F9 运行托盘汇总后台任务', String(await page.locator('.drawer a.li').count()));
  await page.keyboard.press('Escape');
  check(await page.locator('.drawer').count() === 0, 'F9b Esc 关闭抽屉');

  // F10 助手
  await page.click('.tb-btn[data-d="assistant"]'); await page.waitForTimeout(120);
  const m0 = await page.locator('.drawer .msg').count();
  await page.click('.drawer [data-act="ask"][data-q="解释这条根因"]'); await page.waitForTimeout(120);
  check((await page.locator('.drawer .msg').count()) === m0 + 2, 'F10 助手快捷提问追加一轮对话');
  await page.keyboard.press('Escape');

  // F11 筛选与搜索
  await go(page, '/workbench'); await page.waitForTimeout(150);
  await page.selectOption('.th-sel[data-f="sev"]', 'P0'); await page.waitForTimeout(120);
  const p0ok = await page.evaluate(() => Array.from(document.querySelectorAll('[data-region="backlog-body"] tbody tr')).every(tr => tr.querySelector('.tag-P0') && !tr.querySelector('.tag-P1,.tag-P2')));
  check(p0ok, 'F11a 严重度筛选 P0 后所有行都是 P0');
  await page.selectOption('.th-sel[data-f="sev"]', '');
  await page.fill('#wb-q', 'createUser'); await page.waitForTimeout(150);
  const qok = await page.evaluate(() => { const trs = Array.from(document.querySelectorAll('[data-region="backlog-body"] tbody tr')); return trs.length >= 2 && trs.every(tr => /createuser/i.test(tr.innerText)); });
  check(qok && await page.locator('#wb-q').evaluate(el => el === document.activeElement), 'F11b 搜索时表体即时过滤且输入框不丢焦点');
  await page.fill('#wb-q', '');

  // F12 批量：勾选 → 批量修复 → 受并发上限约束
  const before = (await state(page)).runs.filter(r => r.status === 'RUNNING' || r.status === 'WAITING_CONFIRM').length;
  const boxes = page.locator('[data-region="backlog-body"] [data-act="sel"]');
  const nb = Math.min(await boxes.count(), 3);
  for (let i = 0; i < nb; i++) await boxes.nth(i).check();
  check((await page.locator('[data-act="bulk"]').count()) === 1, 'F12a 勾选后出现批量修复');
  await page.click('[data-act="bulk"]'); await page.waitForTimeout(150);
  const after = (await state(page)).runs.filter(r => r.status === 'RUNNING' || r.status === 'WAITING_CONFIRM').length;
  check(after === Math.min(3, before + nb), 'F12b 批量启动并受上限 3 约束', before + ' → ' + after + ' (勾选 ' + nb + ')');

  // F13 待办详情：忽略
  await page.fill('#wb-q', '贫血'); await page.waitForTimeout(150);
  await page.click('[data-act="drawer"][data-id="18980"]'); await page.waitForTimeout(120);
  await page.click('.drawer [data-act="ignore"]'); await page.waitForTimeout(150);
  check(await page.locator('[data-od-id="wb-backlog"]').innerText().then(t => t.indexOf('贫血数据类') < 0), 'F13 忽略后从待办表移除');

  check(errs.length === 0, 'flows: no console/page errors', errs.slice(0, 5).join(' | '));
  await ctx.close();
}

async function narrow(browser) {
  for (const [w, h] of [[390, 844], [768, 1024], [1024, 768]]) {
    const ctx = await browser.newContext({ viewport: { width: w, height: h } });
    const page = await ctx.newPage(); const errs = []; watch(page, errs);
    await page.goto(URL); await page.waitForTimeout(400);
    await page.evaluate(() => { window.hisiDemo.state().ui.scope = 'java-spring-test'; });
    const bad = [];
    for (const r of ['/workbench', '/workbench/runs', '/workbench/run/26', '/workbench/run/27', '/insight/overview', '/insight/graph', '/diagnose/reports', '/diagnose/report/3848924866', '/change/requirement', '/change/merge', '/admin/projects', '/admin/settings']) {
      await go(page, r); await page.waitForTimeout(120);
      const ox = await overflowX(page);
      if (ox > 0) bad.push(r + ':' + ox);
    }
    check(bad.length === 0, 'narrow ' + w + '×' + h + ': 12 个页面无横向溢出', bad.join(', '));
    await go(page, '/workbench'); await page.waitForTimeout(150);
    await page.screenshot({ path: SHOTS + '/n' + w + '-workbench.png' });
      if (w === 390) {
      const m1 = await page.evaluate(() => ({ menu: getComputedStyle(document.querySelector('.menu-btn')).display, cards: getComputedStyle(document.querySelector('.wb-cards')).display, table: getComputedStyle(document.querySelector('.wb-table')).display, rail: document.querySelector('.rail').getBoundingClientRect().right, n: document.querySelectorAll('.wb-card').length }));
      check(m1.menu !== 'none' && m1.cards !== 'none' && m1.table === 'none' && m1.rail <= 0 && m1.n >= 1, 'm1 390：导航收为按钮并移出屏幕，待办改为卡片列表', JSON.stringify(m1));
      }
    await go(page, '/workbench/run/26'); await page.waitForTimeout(150);
    await page.screenshot({ path: SHOTS + '/n' + w + '-run.png' });
    if (w === 390) {
      await page.click('.menu-btn'); await page.waitForTimeout(150);
      check(await page.locator('.hp.menu-open').count() === 1, 'm2 390：打开导航抽屉');
      await page.screenshot({ path: SHOTS + '/n390-menu.png' });
      await page.click('.nav a[href="#/diagnose/reports"]'); await page.waitForTimeout(250);
      check((await page.evaluate(() => document.querySelector('h1').textContent.trim())) === '问题诊断' && await page.locator('.hp.menu-open').count() === 0, 'm3 390：点导航后跳转并收起抽屉');
      await page.click('.tb-btn[data-d="inbox"]'); await page.waitForTimeout(150);
      const dw = await page.locator('.drawer').evaluate(el => el.getBoundingClientRect().width);
      check(Math.round(dw) === 390, 'm4 390：抽屉占满宽度', String(dw));
      await page.screenshot({ path: SHOTS + '/n390-inbox.png' });
      await go(page, '/diagnose/report/3848924866'); await page.waitForTimeout(200);
      await page.screenshot({ path: SHOTS + '/n390-report.png', fullPage: false });
    }
    check(errs.length === 0, 'narrow ' + w + ': no console errors', errs.slice(0, 3).join(' | '));
    await ctx.close();
  }
}

(async () => {
  fs.mkdirSync(SHOTS, { recursive: true });
  const browser = await chromium.launch();
  if (only === 'all' || only === 'overview') await overview(browser);
  if (only === 'all' || only === 'flows') await flows(browser);
  if (only === 'all' || only === 'narrow') await narrow(browser);
  await browser.close();
  const failed = results.filter(r => !r.ok);
  console.log('\nSUMMARY: ' + (results.length - failed.length) + '/' + results.length + ' passed' + (failed.length ? ' — FAILED: ' + failed.map(f => f.name).join('; ') : ''));
  process.exit(failed.length ? 1 : 0);
})().catch(e => { console.error('SCRIPT ERROR', e); process.exit(2); });
