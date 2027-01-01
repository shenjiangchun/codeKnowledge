#!/usr/bin/env bash
# v8 数据初始化脚本：原 Neo4j → 空 Neo4j、原 SQLite → 空 SQLite，并完成路径→ID 映射初始化。
# 用法见 `v8-init.sh --help`；jar 路径可用 HISI_JAR 或 --jar 指定。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
HISI_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
JAR="${HISI_JAR:-}"

ARGS=()
while [ $# -gt 0 ]; do
  case "$1" in
    --jar)
      JAR="${2:-}"
      shift 2
      ;;
    --jar=*)
      JAR="${1#--jar=}"
      shift
      ;;
    *)
      ARGS+=("$1")
      shift
      ;;
  esac
done

if [ -z "$JAR" ]; then
  # 默认取 target 下最新的可执行 jar（排除 sources / original）
  JAR="$(ls -t "$HISI_DIR"/target/devTools-*.jar 2>/dev/null | grep -v -E 'sources|original|javadoc' | head -1 || true)"
fi
if [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
  echo "[v8-init] 找不到可执行后端 jar：请先 mvn package，或用 HISI_JAR / --jar 指定" >&2
  exit 2
fi

# 未显式提供 NEO4J_URI 时，尝试加载 hisi-dev-tool/.env.local（不覆盖已有环境变量）
if [ -z "${NEO4J_URI:-}" ] && [ -f "$HISI_DIR/.env.local" ]; then
  while IFS= read -r line || [ -n "$line" ]; do
    case "$line" in ''|'#'*) continue ;; esac
    key="${line%%=*}"
    val="${line#*=}"
    [ "$key" = "$line" ] && continue
    case "$key" in
      NEO4J_*|V8_*)
        if [ -z "${!key:-}" ]; then
          export "$key=$val"
        fi
        ;;
    esac
  done < "$HISI_DIR/.env.local"
fi

exec "${JAVA_HOME:+$JAVA_HOME/bin/}java" \
  -Dloader.main=com.huawei.hisi.v8.V8DataInitializer \
  -cp "$JAR" \
  org.springframework.boot.loader.launch.PropertiesLauncher \
  "${ARGS[@]}"
