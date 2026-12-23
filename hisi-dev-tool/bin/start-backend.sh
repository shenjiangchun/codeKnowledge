#!/usr/bin/env bash
# ============================================================================
# HiSi DevTool 后端标准启动脚本（Linux/macOS）
#
# 内置「观测三件套 + OOM 即退」（2026-12-23 远端 Tomcat Poller 死亡事故整改）：
#   1. GC 日志：~/.hisi-devtool/logs/gc.log（滚动 5 份 x 50MB，JDK 9+ 语法）
#   2. OOM 时堆转储：~/.hisi-devtool/logs/（*.hprof）
#   3. OOM 时进程直接退出（-XX:+ExitOnOutOfMemoryError）：宁可死透也不要 Poller 僵尸，
#      配合看门狗/计划任务拉起；不需要就删掉这一行。
#
# 用法：JAR_PATH=... HEAP=-Xmx6g ./start-backend.sh
# 应用日志由程序自带 logback 写 ~/.hisi-devtool/devtool.log（滚动），不要依赖 stdout 重定向。
# ============================================================================
set -euo pipefail

JAR_PATH="${JAR_PATH:-devTools-7.0.0.jar}"
HEAP="${HEAP:--Xmx6g}"
LOG_DIR="${LOG_DIR:-$HOME/.hisi-devtool/logs}"

# 日志目录必须先建（目录不存在时 JVM 参数里的文件写不进去）
mkdir -p "$LOG_DIR"

# JDK 9+：-Xlog 统一日志语法；JDK 8 请改回 -Xloggc:"$LOG_DIR/gc.log" -XX:+PrintGCDetails
GC_OPTS=(-Xlog:gc*:file="$LOG_DIR/gc.log":time,uptime,level,tags:filecount=5,filesize=50m)
OOM_OPTS=(-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath="$LOG_DIR/" -XX:+ExitOnOutOfMemoryError)

echo "[start] 启动后端: $JAR_PATH  heap=$HEAP  logs=$LOG_DIR"
exec java "$HEAP" "${GC_OPTS[@]}" "${OOM_OPTS[@]}" -jar "$JAR_PATH"
