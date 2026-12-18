// 从同一份源码生成两个交付文件：可交互原型 + 无限画布。改一处源码，两边同步。
// V2：按三路评审（产品设计 / 功能入口覆盖 / 后端能力符合性）修订；V1 的两个文件原样保留。
const fs = require('fs'), path = require('path');
const SRC = __dirname + '/src';
const OUT = process.argv[2] || 'C:/Users/47583/projects/hisi_dev_tool v5.0/原型';
const VER = process.argv[3] || 'V2 ';
const rd = f => fs.readFileSync(path.join(SRC, f), 'utf8');
const TOKENS = require('./src/tokens.js');
const J = v => JSON.stringify(v);

const appCss = rd('app.css');
const shared = ['core.js', 'screens-a.js', 'screens-b.js', 'screens-c.js', 'screens-d.js', 'screens-e.js', 'screens-f.js', 'screens-g.js'].map(rd).join('\n\n');
const protoJs = rd('proto.js');
const canvasInit = rd('canvas-init.js');
if (/<\/script/i.test(shared + protoJs + canvasInit)) throw new Error('源码里出现 </script，会提前截断脚本');

function block(prefix) {
  return TOKENS.map(t => '  ' + (prefix ? '--hp' + t[0].slice(1) : t[0]) + ': ' + t[1] + ';' + (t[2] ? ' /* ' + t[2] + ' */' : '')).join('\n');
}
// 画布文件：令牌挂在 :root（带 --hp- 前缀，避免覆盖画布自身的变量），再映射到页面内容容器 .hp
const map = '.hp{\n' + TOKENS.map(t => '  ' + t[0] + ': var(--hp' + t[0].slice(1) + ');').join('\n') + '\n}';

const proto = `<!DOCTYPE html>
<html lang="zh-CN" data-zcode-design>
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>HiSi DevTool · 工作台 · 待办与清零</title>
<meta name="description" content="HiSi DevTool 大前端重设计的可交互原型（V2）。示例数据，不连接任何服务。">
<style>
:root {
${block('')}
}
html, body { height: 100%; }
body { margin: 0; background: var(--bg); }
#app { height: 100%; }
${appCss}
</style>
</head>
<body>
<div id="app"></div>
<script>
${shared}

${protoJs}
</script>
</body>
</html>
`;

const STRINGS = `  const UI_STRINGS = {
    projectDescription: ${J('把按「分析引擎」切分的 17 个入口，重排成用户要完成的 5 类任务。\n项目是全局上下文；诊断、待办、修复在同一条接力线上，需要人拍板时才来找人。V2 按三路评审修订：补齐遗漏入口，并把展示与后端真实能力对齐。')},
    tags: ${J(['桌面优先 · 1440 宽', '窄屏可用 · 390 宽', '5 个一级入口 / 15 个页面 + 2 个详情页', '示例数据'])},
    flow: ${J({
      global: '全局：项目范围（可多选）· 搜索 Ctrl K · 待确认 · 运行中 · 助手',
      r1: '证据进来', r2: '看清与评估', handoff: '结论带着证据进入待办，不用手工转交',
      admin: '维护：平台管理（项目接入 · 技能与提示词 · 系统设置）'
    })},
    contextCards: {
      jobs: { title: '用户要完成的 5 类事', items: ${J([
        ['认识项目', '上手或接手：概览、架构健康、代码图谱、依赖关系'],
        ['排查问题', '日志检索、诊断报告、APM 调试，结论直接转修复'],
        ['评估变更', '需求分析与合入会影响什么、要测什么，每个节点由你确认'],
        ['清零技术债', '排优先级、看进度、只在该拍板时出手'],
        ['维护平台', '接入项目、技能、提示词、成员']
      ])} },
      map: { title: '导航对照：旧入口 → 新位置（30 条路由收成 15 个页面 + 2 个详情页）', items: ${J([
        ['知识图谱分析 · 7 个页签', '项目洞察 › 代码图谱 / 依赖关系（依赖矩阵 · 跨服务调用 · 违规与循环）'],
        ['图谱总览下的提示词配置、术语管理', '平台管理 › 技能与提示词'],
        ['架构诊断', '项目洞察 › 架构健康（规则报告 · AI 深度分析 · 健康快照）'],
        ['项目现状分析 /ram/status', '项目洞察 › 概览'],
        ['日志分析 · 报告列表 / 详情 / 追问', '问题诊断 › 诊断报告 / 报告详情（报告内追问）'],
        ['日志检索（DSL 查询）', '问题诊断 › 日志检索'],
        ['APM 调试 · 测试用例', '问题诊断 › APM 调试（接口调试 / 测试用例）'],
        ['需求分析大师 · 8 条路由', '变更评估 › 需求分析（对话 · 影响面 · 实现方案 · 验证 · 技术方案）'],
        ['Phase2 精准定位', '变更评估 › 需求分析 › 精准定位（独立会话）'],
        ['合入分析 · 3 条路由', '变更评估 › 合入分析（逐文件 Diff · 影响 · 测试范围）'],
        ['异常修复 /fix/chat', '工作台 › 修复运行 ›「对话」页签'],
        ['Claude 终端 · Claude 会话 · RAM 对话', '工作台 › Agent 会话（内置 pi：项目绑定问答 + 发起分析；外部 CLI 已移除）'],
        ['RAM 对话', '全局助手（只读的项目问答）'],
        ['项目管理 · 远端项目 · 分组 · 日志接入 · 定时任务', '平台管理 › 项目接入'],
        ['技能市场 · KG 技能套件 · 技能', '平台管理 › 技能与提示词 › 技能 / KG 开发套件'],
        ['系统设置 · 用户管理', '平台管理 › 系统设置（成员与权限）']
      ])} }
    },
    notes: {
      n1: { tag: '已拍板 · 已落地', body: ${J('已拍板：终端已改造为内置 Agent 会话，外部 Claude CLI 全部移除。')} },
      n2: { tag: '待你确认', body: ${J('异常修复的逐步确认对话并入了修复运行的「对话」页签。还需要一个独立入口吗？')} },
      n3: { tag: '已拍板 · 已落地', body: ${J('已拍板：并发改为排队——在途满员新运行排队，槽位空出自动开始，等确认不占线程。')} },
      n4: { tag: '后端缺口（剩余批次）', body: ${J('本轮已落地：待确认/托盘聚合、合入确认门、修复排队。剩余：产物读取、报告列表字段、助手上下文、精准定位免父会话、平台管理杂项、APM。')} }
    },
    typeSamples: ${J([
      { label: '页面标题', size: 20, weight: 600, text: '工作台', font: 'var(--hp-font-sans)' },
      { label: '卡片标题 / 正文', size: 14, weight: 400, text: '修复在后台推进，只有需要你拍板时才来找你。', font: 'var(--hp-font-sans)' },
      { label: '说明', size: 12, weight: 500, text: 'P0 13 · P1 38 · P2 14', font: 'var(--hp-font-sans)' },
      { label: '代码位置', size: 12, weight: 400, text: 'UserServiceImpl#createUser:26', font: 'var(--hp-font-mono)' }
    ])},
    pages: {}, docTitle: 'HiSi DevTool 大前端 · 无限画布',
    zoom: { zoomIn: '放大', zoomOut: '缩小', reset: '复位视图' },
    kbdHints: [['滚动', '平移'], ['Ctrl / ⌘ + 滚动', '缩放'], ['Ctrl / ⌘ + Z', '撤销']],
    sections: { context: '01 项目背景', designSystem: '02 设计系统', deliverables: '03 设计稿' },
    demoTitle: 'HiSi DevTool 大前端重设计',
    designSystemCards: { colorTitle: '色板', typographyTitle: '字体与字号', componentsTitle: '组件', specTitle: '尺寸与规则' },
    rows: {
      fix: '修复流：工作台 → 等你选方案 → 迭代开发 → 已完成',
      fix2: '修复运行的其余状态 · 首次使用 · 待办详情',
      insight: '项目洞察：概览 · 架构健康 · 代码图谱 · 依赖关系',
      insight2: '项目洞察的边界状态与只读助手',
      diagnose: '问题诊断：报告列表 → 报告详情 → APM 调试',
      diagnose2: '日志检索 · Agent 会话 · 报告快照',
      change: '变更评估：需求分析的确认门与产物',
      change2: '精准定位 · 合入分析',
      change3: '合入新建 · 全局待确认 · 运行托盘 · 多项目范围',
      admin: '平台管理：项目接入 · 技能 · KG 开发套件',
      admin2: '系统设置 · 账户菜单',
      narrow: '窄屏 390×844：同一套页面自适应，导航抽屉化'
    },
    hello: '你好'
  };`;

let c = rd('canvas.base.html');
function must(cond, msg) { if (!cond) throw new Error('画布模板结构不符：' + msg); }
function rep(from, to, msg) { must(c.indexOf(from) >= 0, msg); c = c.replace(from, to); }
rep('<html lang="en">', '<html lang="zh-CN" data-zcode-design>', 'html lang');
rep('<title></title>', '<title>HiSi DevTool 大前端 · 无限画布</title>', 'title');
rep('--accent: #c89b6c;', '--accent: #8fb3ff;', 'accent');
rep('--accent-dim: rgba(200,155,108,0.15);', '--accent-dim: rgba(143,179,255,0.16);', 'accent-dim');
rep('</head>', '<style>\n:root{\n' + block('--hp-') + '\n}\n' + map + '\n' + appCss + '\n</style>\n</head>', 'head');
const s0 = c.indexOf('  const UI_STRINGS = {'), s1 = c.indexOf('\n  };', s0);
must(s0 > 0 && s1 > s0, 'UI_STRINGS');
c = c.slice(0, s0) + STRINGS + c.slice(s1 + '\n  };'.length);
const si = c.indexOf('\n<script>\n');
must(si > 0, 'script');
c = c.slice(0, si + 1) + '<script>\n' + shared + '\n</script>\n' + c.slice(si + 1);
const d0 = c.indexOf('  /* ===== demo scene ===== */'), d1 = c.indexOf('  initDemo();', d0);
must(d0 > 0 && d1 > d0, 'demo scene');
c = c.slice(0, d0) + canvasInit + '\n' + c.slice(d1);

fs.mkdirSync(OUT, { recursive: true });
fs.writeFileSync(path.join(OUT, VER + 'HiSi大前端-可交互原型.html'), proto, 'utf8');
fs.writeFileSync(path.join(OUT, VER + 'HiSi大前端-无限画布.html'), c, 'utf8');
console.log('built:', path.join(OUT, VER + 'HiSi大前端-可交互原型.html'), proto.split('\n').length, 'lines');
console.log('built:', path.join(OUT, VER + 'HiSi大前端-无限画布.html'), c.split('\n').length, 'lines');
