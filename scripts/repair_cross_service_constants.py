#!/usr/bin/env python3
"""
存量知识图谱跨服务常量/占位符原位修复脚本（无需重新全量建图）。

适用场景：
  远端已全量建图（例如 50+ 仓），但旧版建图将 @FeignClient(name = XxxConstants.XXX, path = ...)
  以及 ${key:default} 原样写入了 Neo4j 的 :OutboundCall / :EntryPoint，导致跨服务边大量 UNRESOLVED。
  本脚本只读磁盘上被引用到的十几个 *Constants.java 与 application*.yml，秒级原位修复 Neo4j 存量节点，
  随后直接调用既有的 POST /api/knowledge-graph/cross-service/relink 即可重算跨服务边。

零三方依赖（仅用 Python 3 标准库，走 Neo4j HTTP 事务接口 /db/<db>/tx/commit）。

用法：
  1. 预览模式（默认，不写库，打印完整常量解析对照表与未解出清单）：
     python scripts/repair_cross_service_constants.py --env-file hisi-dev-tool/.env.local

  2. 确认映射表无误后落库：
     python scripts/repair_cross_service_constants.py --env-file hisi-dev-tool/.env.local --apply

  3. 落库后调用现有重算接口（无需重建任何仓库图谱）：
     curl -X POST http://localhost:8080/api/knowledge-graph/cross-service/relink -H "Authorization: Bearer <token>"
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

# 匹配可能的 Java 常量引用：CpmConstants.CPM_SERVICE_NAME / Outer.Inner.CONST / com.x.CpmConstants.CONST
CONST_REF_RE = re.compile(
    r"(?<![A-Za-z0-9_$])"
    r"((?:[a-z_][a-z0-9_]*\.)*[A-Z][A-Za-z0-9_$]*(?:\.[A-Z][A-Za-z0-9_$]*)*)"
    r"\.([A-Za-z_][A-Za-z0-9_]*)"
    r"(?![A-Za-z0-9_$(])"
)
PLACEHOLDER_RE = re.compile(r"\$\{([^}:]+)(?::([^}]*))?\}")
PATH_VAR_RE = re.compile(r"\{[^{}]+\}")

SKIP_DIRS = {".git", "target", "build", "node_modules", "dist", ".idea", ".gradle", "out", "__pycache__"}
COMMON_URL_EXTS = {"json", "xml", "html", "htm", "csv", "pdf", "png", "jpg", "jpeg", "gif", "svg", "js", "css", "txt", "zip", "do", "action", "jsp", "xls", "xlsx", "doc", "docx"}
BATCH_SIZE = 300


# ──────────────────────────── Neo4j HTTP 客户端 ────────────────────────────


class Neo4jHttpClient:
    def __init__(self, base_url: str, database: str, user: str, password: str, timeout: int = 60):
        self.endpoint = f"{base_url.rstrip('/')}/db/{database}/tx/commit"
        auth = base64.b64encode(f"{user}:{password}".encode("utf-8")).decode("ascii")
        self.headers = {
            "Content-Type": "application/json",
            "Accept": "application/json",
            "Authorization": f"Basic {auth}",
        }
        self.timeout = timeout

    def query(self, cypher: str, params: Optional[dict] = None) -> List[dict]:
        payload = json.dumps({"statements": [{"statement": cypher, "parameters": params or {}}]}).encode("utf-8")
        req = urllib.request.Request(self.endpoint, data=payload, headers=self.headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                body = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as exc:
            detail = exc.read().decode("utf-8", errors="replace")[:400]
            raise RuntimeError(f"Neo4j HTTP {exc.code}: {detail}") from exc
        except urllib.error.URLError as exc:
            raise RuntimeError(f"无法连接 Neo4j HTTP 接口 {self.endpoint}: {exc}") from exc

        errors = body.get("errors") or []
        if errors:
            raise RuntimeError(f"Neo4j Cypher error: {errors[0].get('code')} - {errors[0].get('message')}")
        results = body.get("results") or []
        if not results:
            return []
        cols = results[0].get("columns") or []
        rows = []
        for entry in results[0].get("data") or []:
            vals = entry.get("row") or []
            rows.append(dict(zip(cols, vals)))
        return rows


# ──────────────────────────── 配置/占位符解析 ────────────────────────────


def load_env_file(path: Path) -> Dict[str, str]:
    env: Dict[str, str] = {}
    if not path.is_file():
        return env
    for raw in path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        env[k.strip()] = v.strip().strip('"').strip("'")
    return env


def parse_properties_file(path: Path, out: Dict[str, str]) -> None:
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        sep = -1
        for i, ch in enumerate(line):
            if ch in ("=", ":"):
                sep = i
                break
        if sep <= 0:
            continue
        k = line[:sep].strip().lower()
        v = line[sep + 1 :].strip()
        if k:
            out[k] = v


def parse_simple_yaml_file(path: Path, out: Dict[str, str]) -> None:
    """轻量 YAML 扁平解析器（纯标准库，处理 Spring application*.yml / bootstrap*.yml 键值）。"""
    try:
        text = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return
    stack: List[Tuple[int, str]] = []
    for raw in text.splitlines():
        stripped = raw.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if stripped == "---":
            stack.clear()
            continue
        if stripped.startswith("- "):
            continue
        indent = len(raw) - len(raw.lstrip(" "))
        # 去掉行尾注释（不在引号内）
        line_no_comment = strip_yaml_inline_comment(stripped)
        if ":" not in line_no_comment:
            continue
        key_part, val_part = line_no_comment.split(":", 1)
        key = key_part.strip().strip('"').strip("'")
        val = val_part.strip()
        if not key:
            continue
        while stack and stack[-1][0] >= indent:
            stack.pop()
        full_key = ".".join([k for _, k in stack] + [key]).lower()
        if val == "" or val in ("|", ">", "|-", ">-"):
            stack.append((indent, key))
        else:
            if (val.startswith('"') and val.endswith('"')) or (val.startswith("'") and val.endswith("'")):
                val = val[1:-1]
            out[full_key] = val


def strip_yaml_inline_comment(s: str) -> str:
    in_single = False
    in_double = False
    for i, ch in enumerate(s):
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif ch == "#" and not in_single and not in_double and (i == 0 or s[i - 1].isspace()):
            return s[:i].rstrip()
    return s


def is_manifest_file(name: str) -> bool:
    lower = name.lower()
    if not (lower.endswith(".yml") or lower.endswith(".yaml") or lower.endswith(".properties")):
        return False
    base = re.sub(r"\.(yml|yaml|properties)$", "", lower)
    return base in ("application", "bootstrap") or base.startswith("application-") or base.startswith("bootstrap-")


def load_project_properties(project_root: Path) -> Dict[str, str]:
    props: Dict[str, str] = {}
    if not project_root.is_dir():
        return props

    def walk(dir_path: Path, depth: int) -> None:
        if depth > 6:
            return
        try:
            entries = list(dir_path.iterdir())
        except OSError:
            return
        configs = [p for p in entries if p.is_file() and is_manifest_file(p.name)]
        subdirs = [p for p in entries if p.is_dir() and p.name not in SKIP_DIRS]
        configs.sort(key=lambda p: (1 if "-" in p.name else 0, p.name))
        for cfg in configs:
            if cfg.name.lower().endswith(".properties"):
                parse_properties_file(cfg, props)
            else:
                parse_simple_yaml_file(cfg, props)
        for sub in subdirs:
            walk(sub, depth + 1)

    walk(project_root, 0)
    return props


def expand_placeholders(raw: str, props: Dict[str, str]) -> Tuple[Optional[str], List[str]]:
    """展开 ${key} / ${key:default}；若有无法解析的占位符，返回 (None, unresolved_keys)。"""
    if "${" not in raw:
        return raw, []
    unresolved: List[str] = []
    out_parts: List[str] = []
    last = 0
    for m in PLACEHOLDER_RE.finditer(raw):
        out_parts.append(raw[last : m.start()])
        key = m.group(1).strip()
        fallback = m.group(2)
        configured = props.get(key.lower())
        if configured:
            out_parts.append(configured.strip())
        elif fallback is not None and fallback.strip() != "":
            out_parts.append(fallback.strip())
        else:
            unresolved.append(m.group(0))
            return None, unresolved
        last = m.end()
    out_parts.append(raw[last:])
    result = "".join(out_parts).strip()
    if "${" in result:
        return None, [result]
    return result, []


# ──────────────────────────── Java 常量解析器 ────────────────────────────


@dataclass
class JavaTypeDecl:
    fqn: str
    simple_suffixes: List[str]
    package: str
    project_path: str
    file_path: str
    imports: List[Tuple[bool, bool, str]] = field(default_factory=list)  # (is_static, is_wildcard, target)
    parents: List[str] = field(default_factory=list)
    fields: Dict[str, str] = field(default_factory=dict)  # field_name -> raw initializer expr


def strip_java_comments(code: str) -> str:
    """移除 Java 注释，同时完整保留字符串字面量与字符字面量。"""
    out: List[str] = []
    i = 0
    n = len(code)
    in_str = False
    in_chr = False
    while i < n:
        ch = code[i]
        nxt = code[i + 1] if i + 1 < n else ""
        if in_str:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == '"':
                in_str = False
            i += 1
            continue
        if in_chr:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            if ch == "'":
                in_chr = False
            i += 1
            continue
        if ch == '"':
            in_str = True
            out.append(ch)
            i += 1
        elif ch == "'":
            in_chr = True
            out.append(ch)
            i += 1
        elif ch == "/" and nxt == "/":
            i += 2
            while i < n and code[i] != "\n":
                i += 1
        elif ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (code[i] == "*" and code[i + 1] == "/"):
                i += 1
            i += 2
            out.append(" ")
        else:
            out.append(ch)
            i += 1
    return "".join(out)


TYPE_HEADER_RE = re.compile(
    r"\b(?:class|interface)\s+([A-Za-z_][A-Za-z0-9_$]*)"
    r"(?:\s*<[^>{}]*>)?"
    r"(?:\s+extends\s+([^{]+?))?"
    r"(?:\s+implements\s+([^{]+?))?"
    r"\s*\{"
)
STRING_FIELD_RE = re.compile(
    r"(?:^|[;{}])\s*(?:@\w+(?:\([^)]*\))?\s*)*"
    r"(?:(?:public|protected|private|static|final)\s+)*"
    r"(?:java\.lang\.)?String\s+([A-Za-z_][A-Za-z0-9_$]*)\s*=\s*([^;]+);",
    re.MULTILINE,
)


def parse_java_constants_file(path: Path, project_path: str) -> List[JavaTypeDecl]:
    try:
        raw = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    code = strip_java_comments(raw)

    pkg_m = re.search(r"^\s*package\s+([A-Za-z0-9_.]+)\s*;", code, re.MULTILINE)
    pkg = pkg_m.group(1) if pkg_m else ""

    imports: List[Tuple[bool, bool, str]] = []
    for imp_m in re.finditer(r"^\s*import\s+(static\s+)?([A-Za-z0-9_.*]+)\s*;", code, re.MULTILINE):
        is_static = bool(imp_m.group(1))
        target = imp_m.group(2)
        is_wild = target.endswith(".*")
        if is_wild:
            target = target[:-2]
        imports.append((is_static, is_wild, target))

    # 找到所有类/接口体（支持嵌套类）
    decls: List[JavaTypeDecl] = []
    # 扫描每个 type header 与其对应大括号范围
    spans: List[Tuple[int, int, str, List[str]]] = []
    for m in TYPE_HEADER_RE.finditer(code):
        name = m.group(1)
        parents: List[str] = []
        for grp in (m.group(2), m.group(3)):
            if grp:
                for p in grp.split(","):
                    p_clean = re.sub(r"<.*>", "", p).strip()
                    if p_clean:
                        parents.append(p_clean)
        open_idx = m.end() - 1
        close_idx = find_matching_brace(code, open_idx)
        if close_idx > open_idx:
            spans.append((open_idx, close_idx, name, parents))

    # 为每个类型计算嵌套 FQN 并抽取其直接成员 String 字段（剔除子类型体）
    for idx, (start, end, name, parents) in enumerate(spans):
        enclosing = [
            (s2, e2, n2)
            for j, (s2, e2, n2, _) in enumerate(spans)
            if j != idx and s2 < start and e2 > end
        ]
        enclosing.sort(key=lambda x: x[0])
        nested_parts = [n2 for _, _, n2 in enclosing] + [name]
        fqn = f"{pkg}.{'.'.join(nested_parts)}" if pkg else ".".join(nested_parts)
        suffixes = [".".join(nested_parts[k:]) for k in range(len(nested_parts))]

        # 剥掉直接子类型体，避免把内部类字段混进外层类
        inner_spans = [
            (s2, e2)
            for j, (s2, e2, _, _) in enumerate(spans)
            if j != idx and s2 > start and e2 < end
        ]
        body = mask_inner_spans(code, start + 1, end, inner_spans)
        # 也剥掉方法体 { ... }，避免局部变量被误认成常量字段
        body_no_methods = strip_brace_blocks(body)

        fields: Dict[str, str] = {}
        for fm in STRING_FIELD_RE.finditer(body_no_methods):
            fname = fm.group(1)
            expr = fm.group(2).strip()
            fields[fname] = expr

        decls.append(
            JavaTypeDecl(
                fqn=fqn,
                simple_suffixes=suffixes,
                package=pkg,
                project_path=project_path,
                file_path=str(path).replace("\\", "/"),
                imports=imports,
                parents=parents,
                fields=fields,
            )
        )
    return decls


def find_matching_brace(code: str, open_idx: int) -> int:
    depth = 0
    in_str = False
    in_chr = False
    i = open_idx
    n = len(code)
    while i < n:
        ch = code[i]
        if in_str:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == '"':
                in_str = False
        elif in_chr:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == "'":
                in_chr = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "'":
                in_chr = True
            elif ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    return i
        i += 1
    return -1


def mask_inner_spans(code: str, start: int, end: int, inner_spans: List[Tuple[int, int]]) -> str:
    if not inner_spans:
        return code[start:end]
    inner_spans.sort()
    pieces: List[str] = []
    cur = start
    for s, e in inner_spans:
        if s > cur:
            pieces.append(code[cur:s])
        cur = max(cur, e + 1)
    if cur < end:
        pieces.append(code[cur:end])
    return "".join(pieces)


def strip_brace_blocks(body: str) -> str:
    """将类体中的方法体/静态块 { ... } 替换成分号，只保留字段声明。"""
    out: List[str] = []
    depth = 0
    in_str = False
    in_chr = False
    i = 0
    n = len(body)
    while i < n:
        ch = body[i]
        if in_str:
            if depth == 0:
                out.append(ch)
            if ch == "\\" and i + 1 < n:
                if depth == 0:
                    out.append(body[i + 1])
                i += 2
                continue
            if ch == '"':
                in_str = False
        elif in_chr:
            if depth == 0:
                out.append(ch)
            if ch == "\\" and i + 1 < n:
                if depth == 0:
                    out.append(body[i + 1])
                i += 2
                continue
            if ch == "'":
                in_chr = False
        else:
            if ch == '"':
                in_str = True
                if depth == 0:
                    out.append(ch)
            elif ch == "'":
                in_chr = True
                if depth == 0:
                    out.append(ch)
            elif ch == "{":
                depth += 1
            elif ch == "}":
                if depth > 0:
                    depth -= 1
                    if depth == 0:
                        out.append(";")
            elif depth == 0:
                out.append(ch)
        i += 1
    return "".join(out)


def split_top_level_plus(expr: str) -> List[str]:
    parts: List[str] = []
    buf: List[str] = []
    depth = 0
    in_str = False
    i = 0
    n = len(expr)
    while i < n:
        ch = expr[i]
        if in_str:
            buf.append(ch)
            if ch == "\\" and i + 1 < n:
                buf.append(expr[i + 1])
                i += 2
                continue
            if ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
                buf.append(ch)
            elif ch == "(":
                depth += 1
                buf.append(ch)
            elif ch == ")":
                depth = max(0, depth - 1)
                buf.append(ch)
            elif ch == "+" and depth == 0:
                parts.append("".join(buf).strip())
                buf = []
            else:
                buf.append(ch)
        i += 1
    tail = "".join(buf).strip()
    if tail:
        parts.append(tail)
    return parts


def unescape_java_string(literal: str) -> str:
    s = literal[1:-1]
    return (
        s.replace('\\"', '"')
        .replace("\\n", "\n")
        .replace("\\r", "\r")
        .replace("\\t", "\t")
        .replace("\\\\", "\\")
    )


class ConstantRegistry:
    def __init__(self, neo4j: Neo4jHttpClient, project_paths: List[str]):
        self.neo4j = neo4j
        self.project_paths = [p for p in project_paths if p]
        self.by_fqn: Dict[str, JavaTypeDecl] = {}
        self.by_suffix: Dict[str, List[JavaTypeDecl]] = defaultdict(list)
        self.loaded_files: Set[str] = set()
        self.searched_simple_names: Set[str] = set()
        self.disk_index: Optional[Dict[str, List[Tuple[str, Path]]]] = None
        self.props_cache: Dict[str, Dict[str, str]] = {}
        self.resolved_log: Dict[str, Tuple[str, str]] = {}  # "Class.FIELD" -> (value, source_file)
        self.unresolved_refs: Counter = Counter()

    def ensure_classes_loaded(self, simple_names: Set[str]) -> None:
        todo = [n for n in simple_names if n not in self.searched_simple_names]
        if not todo:
            return
        self.searched_simple_names.update(todo)

        # Tier 1: Neo4j :Class 节点
        rows = self.neo4j.query(
            """
            MATCH (c:Class)
            WHERE c.filePath IS NOT NULL AND c.className IS NOT NULL
              AND ANY(name IN $names WHERE c.className = name OR c.className ENDS WITH '.' + name)
            RETURN DISTINCT c.className AS className, c.filePath AS filePath, c.projectPath AS projectPath
            """,
            {"names": todo},
        )
        found_names = self._load_rows(rows)

        # Tier 2: Neo4j :Method 节点（兜底历史未建 :Class 的仓）
        missing = [n for n in todo if n not in found_names]
        if missing:
            mrows = self.neo4j.query(
                """
                MATCH (m:Method)
                WHERE m.filePath IS NOT NULL AND m.className IS NOT NULL
                  AND ANY(name IN $names WHERE m.className = name OR m.className ENDS WITH '.' + name)
                RETURN DISTINCT m.className AS className, m.filePath AS filePath, m.projectPath AS projectPath
                """,
                {"names": missing},
            )
            found_names |= self._load_rows(mrows)

        # Tier 3: 磁盘文件名扫描（仅当 Neo4j 未收录该常量类时才触发一次）
        still_missing = [n for n in todo if n not in found_names]
        if still_missing:
            self._ensure_disk_index()
            for name in still_missing:
                for proj, path in (self.disk_index or {}).get(f"{name}.java", []):
                    self._parse_and_register(path, proj)

    def _load_rows(self, rows: List[dict]) -> Set[str]:
        found: Set[str] = set()
        for r in rows:
            fp = r.get("filePath")
            proj = r.get("projectPath") or ""
            if not fp:
                continue
            path = Path(fp)
            if not path.is_file():
                continue
            decls = self._parse_and_register(path, proj)
            for d in decls:
                for sfx in d.simple_suffixes:
                    found.add(sfx)
        return found

    def _ensure_disk_index(self) -> None:
        if self.disk_index is not None:
            return
        idx: Dict[str, List[Tuple[str, Path]]] = defaultdict(list)
        for proj in self.project_paths:
            root = Path(proj)
            if not root.is_dir():
                continue
            for dirpath, dirnames, filenames in os.walk(root):
                dirnames[:] = [d for d in dirnames if d not in SKIP_DIRS]
                for fn in filenames:
                    if fn.endswith(".java"):
                        idx[fn].append((proj, Path(dirpath) / fn))
        self.disk_index = idx

    def _parse_and_register(self, path: Path, project_path: str) -> List[JavaTypeDecl]:
        norm = str(path.resolve()).replace("\\", "/")
        if norm in self.loaded_files:
            return [d for d in self.by_fqn.values() if d.file_path == norm]
        self.loaded_files.add(norm)
        decls = parse_java_constants_file(path, project_path)
        for d in decls:
            self.by_fqn[d.fqn] = d
            for sfx in d.simple_suffixes:
                self.by_suffix[sfx].append(d)
        return decls

    def props_for(self, project_path: str) -> Dict[str, str]:
        if project_path not in self.props_cache:
            self.props_cache[project_path] = load_project_properties(Path(project_path)) if project_path else {}
        return self.props_cache[project_path]

    def resolve_field(self, decl: JavaTypeDecl, field_name: str, visiting: Set[str], visited_types: Set[str]) -> Optional[str]:
        if decl.fqn in visited_types:
            return None
        visited_types.add(decl.fqn)

        if field_name in decl.fields:
            key = f"{decl.fqn}.{field_name}"
            if key in visiting:
                return None
            visiting.add(key)
            try:
                return self.eval_expr(decl.fields[field_name], decl, visiting)
            finally:
                visiting.remove(key)

        # 沿父类 / 父接口查找继承常量
        for parent in decl.parents:
            parent_decl = self._resolve_type_in_context(parent, decl)
            if parent_decl is not None:
                val = self.resolve_field(parent_decl, field_name, visiting, visited_types)
                if val is not None:
                    return val
        return None

    def _resolve_type_in_context(self, type_ref: str, ctx: JavaTypeDecl) -> Optional[JavaTypeDecl]:
        if type_ref in self.by_fqn:
            return self.by_fqn[type_ref]
        top_simple = type_ref.split(".")[0]
        # 1. 精确 import
        for is_static, is_wild, target in ctx.imports:
            if not is_static and not is_wild and target.endswith("." + top_simple):
                fqn = target + type_ref[len(top_simple) :]
                if fqn not in self.by_fqn:
                    self.ensure_classes_loaded({top_simple})
                if fqn in self.by_fqn:
                    return self.by_fqn[fqn]
        # 2. 同包
        if ctx.package:
            fqn = f"{ctx.package}.{type_ref}"
            if fqn not in self.by_fqn:
                self.ensure_classes_loaded({top_simple})
            if fqn in self.by_fqn:
                return self.by_fqn[fqn]
        # 3. 通配 import
        for is_static, is_wild, target in ctx.imports:
            if not is_static and is_wild:
                fqn = f"{target}.{type_ref}"
                if fqn not in self.by_fqn:
                    self.ensure_classes_loaded({top_simple})
                if fqn in self.by_fqn:
                    return self.by_fqn[fqn]
        # 4. 兜底按简单名查找
        self.ensure_classes_loaded({top_simple})
        cands = self.by_suffix.get(type_ref) or []
        return cands[0] if len(cands) == 1 else None

    def eval_expr(self, expr: str, ctx: Optional[JavaTypeDecl], visiting: Set[str]) -> Optional[str]:
        s = expr.strip()
        if not s:
            return None
        # 去外层括号
        while s.startswith("(") and s.endswith(")") and find_matching_paren(s, 0) == len(s) - 1:
            s = s[1:-1].strip()
        # 去强转 (String) xxx
        cast_m = re.match(r"^\(\s*(?:java\.lang\.)?String\s*\)\s*(.+)$", s)
        if cast_m:
            return self.eval_expr(cast_m.group(1), ctx, visiting)
        # 拼接表达式
        parts = split_top_level_plus(s)
        if len(parts) > 1:
            resolved_parts: List[str] = []
            for p in parts:
                v = self.eval_expr(p, ctx, visiting)
                if v is None:
                    return None
                resolved_parts.append(v)
            return "".join(resolved_parts)
        # 字符串字面量
        if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
            return unescape_java_string(s)
        # 裸常量名（同文件/继承/外层类/静态导入）
        if re.match(r"^[A-Za-z_][A-Za-z0-9_$]*$", s) and ctx is not None:
            v = self.resolve_field(ctx, s, visiting, set())
            if v is not None:
                return v
            # 嵌套类可无前缀引用外层类常量（如 Outer.Inner 里直接写 OUTER_CONST）
            outer_fqn = ctx.fqn
            while "." in outer_fqn:
                outer_fqn = outer_fqn.rsplit(".", 1)[0]
                if outer_fqn == ctx.package:
                    break
                outer_decl = self.by_fqn.get(outer_fqn)
                if outer_decl is not None:
                    v = self.resolve_field(outer_decl, s, visiting, set())
                    if v is not None:
                        return v
            for is_static, is_wild, target in ctx.imports:
                if not is_static:
                    continue
                if is_wild:
                    owner = target
                elif target.endswith("." + s):
                    owner = target[: -(len(s) + 1)]
                else:
                    continue
                if owner not in self.by_fqn:
                    self.ensure_classes_loaded({owner.split(".")[-1]})
                owner_decl = self.by_fqn.get(owner)
                if owner_decl is not None:
                    v = self.resolve_field(owner_decl, s, visiting, set())
                    if v is not None:
                        return v
            return None
        # 带类名的常量引用：Class.CONST / Outer.Inner.CONST / com.x.Class.CONST
        if "." in s:
            cls_part, field_name = s.rsplit(".", 1)
            if ctx is not None:
                target_decl = self._resolve_type_in_context(cls_part, ctx)
                if target_decl is not None:
                    return self.resolve_field(target_decl, field_name, visiting, set())
            return self.lookup_constant(cls_part, field_name, ctx.project_path if ctx else "")
        return None

    def lookup_constant(self, class_part: str, field_name: str, prefer_project: str) -> Optional[str]:
        ref_key = f"{class_part}.{field_name}"
        if class_part in self.by_fqn:
            d = self.by_fqn[class_part]
            v = self.resolve_field(d, field_name, set(), set())
            if v is not None:
                self.resolved_log[ref_key] = (v, d.file_path)
                return v

        cands = list(self.by_suffix.get(class_part, []))
        if not cands:
            top = class_part.split(".")[0]
            if top and top[0].isupper():
                self.ensure_classes_loaded({top})
                cands = list(self.by_suffix.get(class_part, []))
        if not cands:
            return None

        # 优先同项目，其次跨项目唯一值
        same_proj = [d for d in cands if prefer_project and d.project_path == prefer_project]
        for d in same_proj:
            v = self.resolve_field(d, field_name, set(), set())
            if v is not None:
                self.resolved_log[ref_key] = (v, d.file_path)
                return v

        values: Dict[str, str] = {}  # value -> file_path
        for d in cands:
            v = self.resolve_field(d, field_name, set(), set())
            if v is not None:
                values[v] = d.file_path
        if len(values) == 1:
            val, src = next(iter(values.items()))
            self.resolved_log[ref_key] = (val, src)
            return val
        if len(values) > 1:
            # 多个仓定义了同名常量且值不同，优先按匹配到的第一条不猜测，记录为歧义未解
            self.unresolved_refs[f"{ref_key} (歧义: {list(values.keys())})"] += 1
        return None


def find_matching_paren(s: str, open_idx: int) -> int:
    depth = 0
    in_str = False
    i = open_idx
    n = len(s)
    while i < n:
        ch = s[i]
        if in_str:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
                if depth == 0:
                    return i
        i += 1
    return -1


# ──────────────────────────── 值修复逻辑 ────────────────────────────


def normalize_template(path: str) -> str:
    if not path:
        return ""
    p = path.strip()
    p = re.sub(r"//+", "/", p)
    p = PATH_VAR_RE.sub("{}", p)
    if p and not p.startswith("/"):
        p = "/" + p
    if len(p) > 1 and p.endswith("/"):
        p = p.rstrip("/")
    return p


def repair_service_value(raw: Optional[str], project_path: str, reg: ConstantRegistry) -> Optional[str]:
    if not raw or not raw.strip():
        return raw
    val = raw.strip()
    changed = False

    # 1. 整体作为 Java 常量/拼接表达式求值（例如 CpmConstants.CPM_SERVICE_NAME 或 PREFIX + "-svc"）
    if CONST_REF_RE.search(val):
        if "+" in val:
            evaluated = reg.eval_expr(val, None, set())
            if evaluated is not None:
                val = evaluated.strip()
                changed = True
        else:
            m = CONST_REF_RE.fullmatch(val)
            if m:
                resolved = reg.lookup_constant(m.group(1), m.group(2), project_path)
                if resolved is not None:
                    val = resolved.strip()
                    changed = True
                else:
                    reg.unresolved_refs[val] += 1

    # 2. 展开 ${key} / ${key:default}
    if "${" in val:
        expanded, bad = expand_placeholders(val, reg.props_for(project_path))
        if expanded is not None:
            val = expanded.strip()
            changed = True
        else:
            for b in bad:
                reg.unresolved_refs[b] += 1

    return val if changed else raw


def repair_path_value(raw: Optional[str], project_path: str, reg: ConstantRegistry) -> Optional[str]:
    if not raw or not raw.strip():
        return raw
    val = raw.strip()
    changed = False

    # 情况 A：含 '+' 拼接表达式（例如 /CpmConstants.PREFIX + "/files/{}"）
    if "+" in val and ('"' in val or CONST_REF_RE.search(val)):
        expr_candidate = val.lstrip("/")
        evaluated = reg.eval_expr(expr_candidate, None, set())
        if evaluated is not None:
            val = evaluated
            changed = True

    # 情况 B：按 token 替换常量引用（例如 /CpmConstants.CPM_CONTEXT_PATH/files/{}）
    if CONST_REF_RE.search(val):
        def repl(m: re.Match) -> str:
            nonlocal changed
            field_name = m.group(2)
            resolved = reg.lookup_constant(m.group(1), field_name, project_path)
            if resolved is not None:
                changed = True
                return resolved.strip()
            if field_name.lower() not in COMMON_URL_EXTS:
                reg.unresolved_refs[m.group(0)] += 1
            return m.group(0)

        val = CONST_REF_RE.sub(repl, val)

    # 情况 C：展开 ${...} 占位符
    if "${" in val:
        expanded, bad = expand_placeholders(val, reg.props_for(project_path))
        if expanded is not None:
            val = expanded
            changed = True
        else:
            for b in bad:
                reg.unresolved_refs[b] += 1

    if not changed:
        return raw
    return normalize_template(val)


def repair_entry_key(entry_type: str, entry_key: Optional[str], project_path: str, reg: ConstantRegistry) -> Optional[str]:
    if not entry_key:
        return entry_key
    if entry_type == "FEIGN_CLIENT" and "|" in entry_key:
        svc_part, rest = entry_key.split("|", 1)
        new_svc = repair_service_value(svc_part, project_path, reg) or svc_part
        if " " in rest:
            verb, p = rest.split(" ", 1)
            new_p = repair_path_value(p, project_path, reg) or p
            return f"{new_svc}|{verb} {new_p}"
        return f"{new_svc}|{rest}"
    if entry_type == "HTTP" and " " in entry_key:
        verb, p = entry_key.split(" ", 1)
        new_p = repair_path_value(p, project_path, reg) or p
        return f"{verb} {new_p}"
    return entry_key


def extract_needed_simple_names(values: List[Optional[str]]) -> Set[str]:
    names: Set[str] = set()
    for v in values:
        if not v:
            continue
        for m in CONST_REF_RE.finditer(v):
            cls_part = m.group(1)
            # com.x.CpmConstants -> CpmConstants; Outer.Inner -> Outer
            segs = cls_part.split(".")
            first_upper = next((s for s in segs if s and s[0].isupper()), None)
            if first_upper:
                names.add(first_upper)
    return names


# ──────────────────────────── 主流程 ────────────────────────────


def main() -> int:
    parser = argparse.ArgumentParser(description="存量 Neo4j 跨服务常量/占位符秒级原位修复脚本（无需重建图谱）")
    parser.add_argument("--neo4j-http", default=None, help="Neo4j HTTP 地址，默认 http://127.0.0.1:7474")
    parser.add_argument("--database", default="neo4j", help="Neo4j 数据库名，默认 neo4j")
    parser.add_argument("--user", default=None, help="Neo4j 用户名（默认读环境变量或 .env.local）")
    parser.add_argument("--password", default=None, help="Neo4j 密码（默认读环境变量或 .env.local）")
    parser.add_argument("--env-file", default=None, help="可选 .env.local 文件路径，用于自动读取 Neo4j 凭据")
    parser.add_argument("--application-yml", default=None, help="可选 Spring application*.yml 文件路径，用于读取 hisi.neo4j.* / spring.neo4j.* 配置")
    parser.add_argument("--extra-roots", default=None, help="可选额外源码根目录（逗号分隔），当常量类所在仓未入库时兜底扫描")
    parser.add_argument("--apply", action="store_true", help="真正写入 Neo4j；不传则为只读 --dry-run 预览")
    args = parser.parse_args()

    t0 = time.time()
    file_env = load_env_file(Path(args.env_file)) if args.env_file else {}
    yml_props: Dict[str, str] = {}
    if args.application_yml:
        parse_simple_yaml_file(Path(args.application_yml), yml_props)
    env_lookup = {k.lower(): v for k, v in {**file_env, **os.environ}.items()}

    def from_yml(*keys: str) -> str:
        for k in keys:
            raw = yml_props.get(k)
            if raw:
                expanded, _ = expand_placeholders(raw, env_lookup)
                return expanded if expanded is not None else raw
        return ""

    neo4j_http = (
        args.neo4j_http
        or os.environ.get("NEO4J_HTTP_URL")
        or file_env.get("NEO4J_HTTP_URL")
        or "http://127.0.0.1:7474"
    )
    database = args.database
    if database == "neo4j":
        yml_db = from_yml("neo4j.database", "hisi.neo4j.database", "spring.data.neo4j.database")
        if yml_db:
            database = yml_db
    user = (
        args.user
        or os.environ.get("NEO4J_USERNAME")
        or os.environ.get("NEO4J_USER")
        or file_env.get("NEO4J_USERNAME")
        or file_env.get("NEO4J_USER")
        or from_yml("neo4j.username", "hisi.neo4j.username", "spring.neo4j.authentication.username")
        or "neo4j"
    )
    password = (
        args.password
        or os.environ.get("NEO4J_PASSWORD")
        or file_env.get("NEO4J_PASSWORD")
        or from_yml("neo4j.password", "hisi.neo4j.password", "spring.neo4j.authentication.password")
        or ""
    )
    if not password:
        print("错误：未提供 Neo4j 密码，请通过 --password、环境变量 NEO4J_PASSWORD、--env-file 或 --application-yml 指定。", file=sys.stderr)
        return 2

    client = Neo4jHttpClient(neo4j_http, database, user, password)
    mode = "APPLY" if args.apply else "DRY-RUN"
    print(f"=== 存量跨服务常量原位修复 [{mode}] ({neo4j_http}, db={database}) ===")

    # 1. 查询所有已知项目路径
    proj_rows = client.query(
        """
        MATCH (s:Service) WHERE s.projectPath IS NOT NULL RETURN DISTINCT s.projectPath AS p
        UNION
        MATCH (e:EntryPoint) WHERE e.projectPath IS NOT NULL RETURN DISTINCT e.projectPath AS p
        UNION
        MATCH (o:OutboundCall) WHERE o.projectPath IS NOT NULL RETURN DISTINCT o.projectPath AS p
        """
    )
    project_paths = [r["p"] for r in proj_rows if r.get("p")]
    if args.extra_roots:
        for extra in args.extra_roots.split(","):
            extra = extra.strip()
            if extra and extra not in project_paths:
                project_paths.append(extra)
    print(f"已登记项目路径数: {len(project_paths)}")

    # 2. 检查缺失 microService 的入口数
    ms_rows = client.query(
        """
        MATCH (e:EntryPoint)
        WHERE e.microService IS NULL OR trim(e.microService) = ''
        MATCH (s:Service {projectPath: e.projectPath})
        WHERE s.serviceName IS NOT NULL AND trim(s.serviceName) <> ''
        RETURN count(e) AS cnt
        """
    )
    missing_ms_count = int(ms_rows[0]["cnt"]) if ms_rows else 0

    # 3. 查询待检查的 :OutboundCall 与 :EntryPoint
    outbounds = client.query(
        """
        MATCH (o:OutboundCall)
        WHERE (o.targetServiceName IS NOT NULL AND (o.targetServiceName CONTAINS '.' OR o.targetServiceName CONTAINS '${'))
           OR (o.path IS NOT NULL AND (o.path CONTAINS '.' OR o.path CONTAINS '${' OR o.path CONTAINS '+'))
        RETURN o.outboundId AS outboundId,
               o.projectPath AS projectPath,
               o.targetServiceName AS targetServiceName,
               o.httpMethod AS httpMethod,
               o.path AS path
        """
    )
    entries = client.query(
        """
        MATCH (e:EntryPoint)
        WHERE e.entryType IN ['HTTP', 'FEIGN_CLIENT']
          AND (
            (e.serviceName IS NOT NULL AND (e.serviceName CONTAINS '.' OR e.serviceName CONTAINS '${'))
            OR (e.path IS NOT NULL AND (e.path CONTAINS '.' OR e.path CONTAINS '${' OR e.path CONTAINS '+'))
            OR (e.entryKey IS NOT NULL AND (e.entryKey CONTAINS '.' OR e.entryKey CONTAINS '${' OR e.entryKey CONTAINS '+'))
          )
        RETURN e.entryId AS entryId,
               e.projectPath AS projectPath,
               e.entryType AS entryType,
               e.entryKey AS entryKey,
               e.serviceName AS serviceName,
               e.path AS path
        """
    )
    print(f"候选待检节点: OutboundCall={len(outbounds)}, EntryPoint={len(entries)}, 缺 microService 入口={missing_ms_count}")

    # 4. 一次性定位并加载所有被引用的常量类源文件
    all_raw_vals: List[Optional[str]] = []
    for o in outbounds:
        all_raw_vals.extend([o.get("targetServiceName"), o.get("path")])
    for e in entries:
        all_raw_vals.extend([e.get("serviceName"), e.get("path"), e.get("entryKey")])

    needed_classes = extract_needed_simple_names(all_raw_vals)
    reg = ConstantRegistry(client, project_paths)
    if needed_classes:
        print(f"提取到候选常量类名 ({len(needed_classes)}): {', '.join(sorted(needed_classes)[:30])}")
        reg.ensure_classes_loaded(needed_classes)
        print(f"已加载常量源文件数: {len(reg.loaded_files)} (解析出类声明 {len(reg.by_fqn)} 个)")

    # 5. 计算 OutboundCall 修复项
    outbound_updates: List[dict] = []
    outbound_samples: List[Tuple[str, str, str, str]] = []
    for o in outbounds:
        proj = o.get("projectPath") or ""
        old_svc = o.get("targetServiceName")
        old_path = o.get("path")
        new_svc = repair_service_value(old_svc, proj, reg)
        new_path = repair_path_value(old_path, proj, reg)
        if new_svc != old_svc or new_path != old_path:
            outbound_updates.append(
                {
                    "outboundId": o["outboundId"],
                    "targetServiceName": new_svc,
                    "path": new_path,
                }
            )
            if len(outbound_samples) < 20:
                outbound_samples.append((str(old_svc), str(new_svc), str(old_path), str(new_path)))

    # 6. 计算 EntryPoint 修复项
    entry_updates: List[dict] = []
    entry_samples: List[Tuple[str, str, str, str]] = []
    for e in entries:
        proj = e.get("projectPath") or ""
        etype = e.get("entryType") or ""
        old_svc = e.get("serviceName")
        old_path = e.get("path")
        old_key = e.get("entryKey")
        new_svc = repair_service_value(old_svc, proj, reg) if etype == "FEIGN_CLIENT" else old_svc
        new_path = repair_path_value(old_path, proj, reg)
        new_key = repair_entry_key(etype, old_key, proj, reg)
        if new_svc != old_svc or new_path != old_path or new_key != old_key:
            entry_updates.append(
                {
                    "entryId": e["entryId"],
                    "serviceName": new_svc,
                    "path": new_path,
                    "entryKey": new_key,
                }
            )
            if len(entry_samples) < 20:
                entry_samples.append((str(old_svc), str(new_svc), str(old_key), str(new_key)))

    # 7. 打印清晰诊断报告
    print("\n--- 成功解析的常量映射表 ---")
    if reg.resolved_log:
        for ref, (val, src) in sorted(reg.resolved_log.items()):
            print(f"  {ref}  =>  {val!r}   ({src})")
    else:
        print("  (无)")

    if reg.unresolved_refs:
        print("\n--- 仍未解出的常量 / 占位符（可按此定位是否在三方 jar 或未入库仓中） ---")
        for ref, cnt in reg.unresolved_refs.most_common(30):
            print(f"  [{cnt} 次] {ref}")

    if outbound_samples:
        print(f"\n--- OutboundCall 修复样例（共 {len(outbound_updates)} 条） ---")
        for os_, ns_, op_, np_ in outbound_samples:
            print(f"  svc: {os_} -> {ns_} | path: {op_} -> {np_}")

    if entry_samples:
        print(f"\n--- EntryPoint 修复样例（共 {len(entry_updates)} 条） ---")
        for os_, ns_, ok_, nk_ in entry_samples:
            print(f"  svc: {os_} -> {ns_} | key: {ok_} -> {nk_}")

    print(
        f"\n汇总: 缺 microService 入口={missing_ms_count}, "
        f"待修 OutboundCall={len(outbound_updates)}, 待修 EntryPoint={len(entry_updates)}"
    )

    if not args.apply:
        print(f"\n[DRY-RUN 完成，耗时 {time.time() - t0:.2f}s，未写入 Neo4j]")
        print("确认以上映射表无误后，加 --apply 执行落库，随后调用 POST /api/knowledge-graph/cross-service/relink 重算跨服务边。")
        return 0

    # 8. 批量落库
    updated_ms = 0
    if missing_ms_count > 0:
        r = client.query(
            """
            MATCH (e:EntryPoint)
            WHERE e.microService IS NULL OR trim(e.microService) = ''
            MATCH (s:Service {projectPath: e.projectPath})
            WHERE s.serviceName IS NOT NULL AND trim(s.serviceName) <> ''
            SET e.microService = s.serviceName
            RETURN count(e) AS updated
            """
        )
        updated_ms = int(r[0]["updated"]) if r else 0

    updated_ob = 0
    for i in range(0, len(outbound_updates), BATCH_SIZE):
        batch = outbound_updates[i : i + BATCH_SIZE]
        r = client.query(
            """
            UNWIND $rows AS row
            MATCH (o:OutboundCall {outboundId: row.outboundId})
            SET o.targetServiceName = row.targetServiceName,
                o.path = row.path
            RETURN count(o) AS updated
            """,
            {"rows": batch},
        )
        updated_ob += int(r[0]["updated"]) if r else 0

    updated_ep = 0
    for i in range(0, len(entry_updates), BATCH_SIZE):
        batch = entry_updates[i : i + BATCH_SIZE]
        r = client.query(
            """
            UNWIND $rows AS row
            MATCH (e:EntryPoint {entryId: row.entryId})
            SET e.serviceName = row.serviceName,
                e.path = row.path,
                e.entryKey = row.entryKey
            RETURN count(e) AS updated
            """,
            {"rows": batch},
        )
        updated_ep += int(r[0]["updated"]) if r else 0

    print(
        f"\n[APPLY 完成，耗时 {time.time() - t0:.2f}s] "
        f"回填 microService={updated_ms}, 更新 OutboundCall={updated_ob}, 更新 EntryPoint={updated_ep}"
    )
    print("下一步：调用现有接口 POST /api/knowledge-graph/cross-service/relink（无需重建图谱）重算跨服务边。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
