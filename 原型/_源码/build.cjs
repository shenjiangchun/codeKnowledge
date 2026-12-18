// 从同一份源码生成两个交付文件：可交互原型 + 无限画布。改一处源码，两边同步。
const fs = require('fs'), path = require('path');
const SRC = __dirname + '/src';
const OUT = process.argv[2] || 'C:/Users/47583/projects/hisi_dev_tool v5.0/原型';
const rd = f => fs.readFileSync(path.join(SRC, f), 'utf8');
const TOKENS = require('./src/tokens.js');
const J = v => JSON.stringify(v);

const appCss = rd('app.css');
const shared = ['core.js', 'screens-a.js', 'screens-b.js', 'screens-c.js', 'screens-d.js', 'screens-e.js'].map(rd).join('\n\n');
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
<meta name="description" content="HiSi DevTool 大前端重设计的可交互原型。示例数据，不连接任何服务。">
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
    projectDescription: ${J('把按「分析引擎」切分的 17 个入口，重排成用户要完成的 5 类任务。\n项目是全局上下文；诊断、待办、修复在同一条接力线上，需要人拍板时才来找人。')},
    tags: ${J(['桌面优先 · 1440 宽', '窄屏可用 · 390 宽', '5 个一级入口 / 13 个页面', '示例数据'])},
    flow: ${J({
      global: '全局：项目范围 · 搜索 Ctrl K · 待确认 · 运行中 · 助手',
      r1: '证据进来', r2: '看清与评估', handoff: '结论带着证据进入待办，不用手工转交',
      admin: '维护：平台管理（项目接入 · 技能与提示词 · 系统设置）'
    })},
    contextCards: {
      jobs: { title: '用户要完成的 5 类事', items: ${J([
        ['认识项目', '上手或接手：概览、架构健康、代码图谱'],
        ['排查问题', '从日志、调用链到根因，结论直接转修复'],
        ['评估变更', '需求与合入会影响什么、要测什么'],
        ['清零技术债', '排优先级、看进度、只在该拍板时出手'],
        ['维护平台', '接入项目、技能、提示词、成员']
      ])} },
      map: { title: '导航对照：旧入口 → 新位置（30 条路由收成 13 个页面 + 2 个详情页）', items: ${J([
        ['知识图谱分析 · 7 个页签', '项目洞察 › 代码图谱 / 依赖关系'],
        ['图谱总览下的提示词配置、术语管理', '平台管理 › 技能与提示词'],
        ['架构诊断', '项目洞察 › 架构健康'],
        ['项目现状分析 /ram/status', '项目洞察 › 概览'],
        ['日志分析 · 报告详情', '问题诊断 › 诊断报告 / 报告详情'],
        ['APM 调试', '问题诊断 › APM 调试'],
        ['需求分析大师 · 8 条路由', '变更评估 › 需求分析（对话 + 三个产物页签）'],
        ['合入分析 · 3 条路由', '变更评估 › 合入分析（一条步进流）'],
        ['异常修复 /fix/chat', '工作台 › 修复运行（同一套 8 阶段）'],
        ['Claude 终端 · Claude 会话 · RAM 对话', '全局助手（随页面带上下文）'],
        ['项目管理 · 远端项目 · 分组 · 定时任务', '平台管理 › 项目接入'],
        ['系统设置 · 用户管理', '平台管理 › 系统设置']
      ])} }
    },
    notes: {
      n1: { tag: '待你确认', body: ${J('Claude 终端并入全局助手。是否还要保留一个独立的终端页？')} },
      n2: { tag: '待你确认', body: ${J('异常修复对话并入工作台的修复运行。逐步确认的修复方式是否另留入口？')} },
      n3: { tag: '待你确认', body: ${J('向量生成、测试建议、重构建议原来在「生成中心」。放在项目接入还是代码图谱？')} }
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
      insight: '项目洞察：概览 · 架构健康 · 代码图谱 · 依赖关系',
      diagnose: '问题诊断：报告列表 → 报告详情 → 追问助手 · APM 调试',
      change: '变更评估与全局待确认：需求澄清 · 精准定位 · 合入结论',
      admin: '平台管理与全局运行托盘',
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
fs.writeFileSync(path.join(OUT, 'HiSi大前端-可交互原型.html'), proto, 'utf8');
fs.writeFileSync(path.join(OUT, 'HiSi大前端-无限画布.html'), c, 'utf8');
console.log('built:', path.join(OUT, 'HiSi大前端-可交互原型.html'), proto.split('\n').length, 'lines');
console.log('built:', path.join(OUT, 'HiSi大前端-无限画布.html'), c.split('\n').length, 'lines');
