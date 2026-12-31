// 从同一份源码生成 V5 可交互原型：HiSi 项目平台（项目域统一 + LlmWiki + MCP 接入）。
// 复用 V3/V4 设计令牌；示例数据，不连接任何服务。
const fs = require('fs'), path = require('path');
const SRC = __dirname + '/src';
const OUT = process.argv[2] || path.join(__dirname, '..');
const rd = f => fs.readFileSync(path.join(SRC, f), 'utf8');
const TOKENS = require('./src/tokens.js');

const appCss = rd('base.css') + '\n' + rd('app.css');
const data = rd('data.js');
const screens = rd('screens.js');
const logic = rd('app.js');
if (/<\/script/i.test(appCss + data + screens + logic)) throw new Error('源码里出现 </script，会提前截断脚本');

const root = ':root {\n' + TOKENS.map(t => '  ' + t[0] + ': ' + t[1] + ';' + (t[2] ? ' /* ' + t[2] + ' */' : '')).join('\n') + '\n}';

const proto = `<!DOCTYPE html>
<html lang="zh-CN" data-zcode-design>
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>HiSi DevTool · 项目平台 V5 原型（项目域 / LlmWiki / MCP 接入）</title>
<meta name="description" content="HiSi 项目平台 V5 可交互原型：统一项目域、项目级 LlmWiki 渐进式披露、MCP 免登录接入。示例数据，不连接任何服务。">
<style>
${root}
html, body { height: 100%; }
body { margin: 0; background: var(--bg); font-family: var(--font-sans); color: var(--fg); }
#app { height: 100%; }
${appCss}
</style>
</head>
<body>
<div id="app"></div>
<script>
${data}
${screens}
${logic}
</script>
</body>
</html>
`;

const outFile = path.join(OUT, 'V5 HiSi项目平台-可交互原型.html');
fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, proto, 'utf8');
console.log('written:', outFile, proto.length, 'bytes');
