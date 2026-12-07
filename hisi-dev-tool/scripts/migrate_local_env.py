# -*- coding: utf-8 -*-
"""migrate_local_env.py — 把本机 application-local.yml 里的密钥/本地覆盖搬进 .env.local（v6.0 T1.6）。

背景：application-local.yml 不再被加载（也不会进 jar），后端改从工作目录的 .env.local / 环境变量取值。

用法（在 hisi-dev-tool 目录下）：
    python scripts/migrate_local_env.py [--dir <hisi-dev-tool 目录>] [--dry-run]

行为：
  - 读 src/main/resources/application-local.yml，按 MAPPING 映射成环境变量；
    迁移表之外的键不自动迁移（.env.local 要能被 shell source，只能放 NAME=value），只报键名；
  - .env.local 里已有同名变量：值相同跳过，值不同保留已有值并提示（不覆盖）；
  - 其余追加到 .env.local 末尾的标记段；可重复执行，标记段只保留一份；
  - 值无法用「shell 与 properties 都安全」的形式表达时（含空格、引号、$ 等）不自动迁移，只报键名；
  - 全程不打印任何值，只打印变量名与处理结果；不改 application-local.yml（确认后可自行删除）。
"""
import argparse
import io
import os
import re
import sys

sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding='utf-8', errors='replace')

MAPPING = {
    'embedding.api-key': 'EMBEDDING_API_KEY',
    'text-model.api-key': 'TEXT_MODEL_API_KEY',
    'neo4j.password': 'NEO4J_PASSWORD',
    'neo4j.database': 'NEO4J_DATABASE',
    'hisi.apm.diagnose.llm.api-key': 'APM_DIAGNOSE_LLM_API_KEY',
    'anthropic.api-key': 'ANTHROPIC_API_KEY',
    'anthropic.base-url': 'ANTHROPIC_URL',
    'anthropic.model': 'ANTHROPIC_MODEL',
    'proxy.enabled': 'PROXY_ENABLED',
    'jwt.secret': 'JWT_SECRET',
}

# Spring AI 的模型 starter 已随 ChatClient 迁移 pi 一并移除，这些键没有消费方
DEAD_PREFIXES = ('spring.ai.anthropic.',)

MARK_BEGIN = '# >>> migrated from application-local.yml (v6.0 T1.6) >>>'
MARK_END = '# <<< end migrated <<<'

YAML_LEAF = re.compile(r'^(\s*)([A-Za-z0-9_.\[\]"-]+):(\s+(.*))?$')
ENV_LINE = re.compile(r'^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_.-]*)=(.*)$')
PLACEHOLDER = re.compile(r'^\$\{([A-Za-z0-9_]+)(?::(.*))?\}$')
# 对 shell 与 properties 都安全的值：不含空白、引号、#、! 与 shell 元字符；允许 = / : ? & * , - _ . % + @ ~ [ ]
SAFE_VALUE = re.compile(r"^[A-Za-z0-9_./:?&*,+%@\[\]~=:*-]*$")


def yaml_leaves(path):
    """极简 YAML 叶子提取：返回 [(键路径, 原始值)]。只处理「缩进 + key: value」这种写法。"""
    out = []
    stack = []
    with open(path, encoding='utf-8', errors='replace') as f:
        for raw in f:
            line = raw.rstrip('\n').replace('\r', '')
            if not line.strip() or line.lstrip().startswith('#'):
                continue
            m = YAML_LEAF.match(line)
            if not m:
                continue
            indent, key, value = len(m.group(1)), m.group(2), (m.group(3) or '').strip()
            while stack and stack[-1][0] >= indent:
                stack.pop()
            stack.append((indent, key))
            if value and not value.startswith('#'):
                out.append(('.'.join(k for _, k in stack), value))
    return out


def unquote(value):
    if len(value) >= 2 and value[0] == value[-1] and value[0] in '"\'':
        return value[1:-1]
    return value


def resolve_placeholder(value):
    """`${VAR}` / `${VAR:default}` → (取到的值, 说明)；取不到返回 (None, 说明)。非占位符原样返回。"""
    m = PLACEHOLDER.match(value)
    if not m:
        return value, None
    name, default = m.group(1), m.group(2)
    from_env = os.environ.get(name)
    if from_env:
        return from_env, '占位符，已由环境变量 %s 提供' % name
    if default:
        return default, '占位符，取其默认值'
    return None, '占位符且无默认值，跳过'


def env_names(lines):
    """行列表里出现的变量 → 去掉引号后的值。"""
    names = {}
    for line in lines:
        m = ENV_LINE.match(line)
        if m:
            names.setdefault(m.group(1), unquote(m.group(2).strip()))
    return names


def strip_marker_block(lines):
    """去掉上一次迁移写入的标记段。"""
    if MARK_BEGIN not in lines:
        return lines
    start = lines.index(MARK_BEGIN)
    end = lines.index(MARK_END, start) if MARK_END in lines[start:] else len(lines) - 1
    return lines[:start] + lines[end + 1:]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--dir', default='.', help='hisi-dev-tool 目录（默认当前目录）')
    parser.add_argument('--dry-run', action='store_true', help='只列出将写入的变量名，不改文件')
    args = parser.parse_args()

    base = os.path.abspath(args.dir)
    yml = os.path.join(base, 'src', 'main', 'resources', 'application-local.yml')
    env_path = os.path.join(base, '.env.local')
    if not os.path.isfile(yml):
        print('没有找到 %s，无需迁移。' % os.path.relpath(yml, base))
        return 0

    lines = []
    if os.path.isfile(env_path):
        with open(env_path, encoding='utf-8', errors='replace') as f:
            lines = f.read().split('\n')
    outside = strip_marker_block(lines)
    outside_names = env_names(outside)

    seen = {}
    skipped = []
    dropped = []
    for key, raw in yaml_leaves(yml):
        if key.startswith(DEAD_PREFIXES):
            dropped.append(key)
            continue
        if key not in MAPPING:
            # .env.local 还要能被 restart-backend.sh 当 shell 脚本 source，只能放「NAME=value」；
            # 带点的配置键写不进来，这类本机覆盖改走启动参数（--键=值）
            skipped.append((key, '不在迁移表内，请改用启动参数 --%s=<值>（值不在此显示）' % key))
            continue
        name = MAPPING[key]
        value, note = resolve_placeholder(unquote(raw))
        if value is None or value == '':
            skipped.append((name, note or '空值，跳过'))
            continue
        if not SAFE_VALUE.match(value):
            skipped.append((name, '值含空格/引号/特殊字符，请手工处理'))
            continue
        if name in seen and seen[name] != value:
            skipped.append((name, '多个键映射到同一变量但值不一致（%s），请手工确认' % key))
            seen.pop(name, None)
            continue
        seen[name] = value

    final = []
    for name, value in sorted(seen.items()):
        if name in outside_names:
            same = outside_names[name] == value
            skipped.append((name, '已在 .env.local 中且值相同' if same else '已在 .env.local 中且值不同，保留现有值不覆盖'))
            continue
        final.append((name, value))

    print('application-local.yml → .env.local（%s）' % ('预览，不改文件' if args.dry_run else '写入'))
    for name, _ in final:
        print('  迁移  %s' % name)
    for name, why in sorted(set(skipped)):
        print('  跳过  %s：%s' % (name, why))
    for key in sorted(set(dropped)):
        print('  丢弃  %s：Spring AI 模型 starter 已移除，无消费方' % key)

    if args.dry_run or not final:
        return 0

    body = outside[:]
    while body and body[-1].strip() == '':
        body.pop()
    body += ['', MARK_BEGIN] + ['%s=%s' % (n, v) for n, v in final] + [MARK_END, '']
    with open(env_path, 'w', encoding='utf-8', newline='\n') as f:
        f.write('\n'.join(body))
    print('已写入 %s（%d 个变量）。确认后端读取正常后，可删除 application-local.yml（它已不再被加载）。'
          % (os.path.relpath(env_path, base), len(final)))
    return 0


if __name__ == '__main__':
    sys.exit(main())
