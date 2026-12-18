// 从同一份源码生成 V4 可交互原型：HiSi 团队原生平台（v7.0 规格的页面形态）。
// 复用 V3 设计令牌；示例数据，不连接任何服务。
const fs = require('fs'), path = require('path');
const SRC = __dirname + '/src';
const OUT = process.argv[2] || 'C:/Users/47583/projects/hisi_dev_tool v5.0/原型';
const rd = f => fs.readFileSync(path.join(SRC, f), 'utf8');
const TOKENS = require('../_源码V3/src/tokens.js');
const J = v => JSON.stringify(v);

const appCss = rd('app.css');
const data = rd('data.js');
const screens = ['screens-a.js', 'screens-b.js'].map(rd).join('\n\n');
const logic = rd('app.js');
if (/<\/script/i.test(appCss + data + screens + logic)) throw new Error('源码里出现 </script，会提前截断脚本');

const root = ':root {\n' + TOKENS.map(t => '  ' + t[0] + ': ' + t[1] + ';' + (t[2] ? ' /* ' + t[2] + ' */' : '')).join('\n') + '\n}';

const proto = `<!DOCTYPE html>
<html lang="zh-CN" data-zcode-design>
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>HiSi DevTool · 团队原生平台 V4 原型</title>
<meta name="description" content="HiSi 团队原生平台（v7.0 规格）可交互原型。示例数据，不连接任何服务。">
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

const outFile = path.join(OUT, 'V4 HiSi团队平台-可交互原型.html');
fs.mkdirSync(path.dirname(outFile), { recursive: true });
fs.writeFileSync(outFile, proto, 'utf8');
console.log('written:', outFile, proto.length, 'bytes');
