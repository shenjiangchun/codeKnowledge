@echo off
REM ============================================================================
REM HiSi DevTool 后端标准启动脚本（Windows）
REM
REM 内置「观测三件套 + OOM 即退」（2026-12-23 远端 Tomcat Poller 死亡事故整改）：
REM   1. GC 日志：%USERPROFILE%\.hisi-devtool\logs\gc.log（滚动 5 份 x 50MB，JDK 9+ 语法）
REM   2. OOM 时堆转储：%USERPROFILE%\.hisi-devtool\logs\（*.hprof）
REM   3. OOM 时进程直接退出（-XX:+ExitOnOutOfMemoryError）：
REM      宁可死透也不要「TCP 通、HTTP 永不回」的 Poller 僵尸——配合看门狗/计划任务拉起。
REM      不需要这个行为就删掉这一行。
REM
REM 用法：把 JAR_PATH 改成你的 jar 路径；-Xmx 按机器内存调整（建议不超过物理内存的一半，
REM 且留出 Neo4j 等其它进程的份额；曾有一台 16GB 机器 6g 堆 + Neo4j 把空闲内存压到 ~2.9GB）。
REM 应用日志由程序自带 logback 写 %USERPROFILE%\.hisi-devtool\devtool.log（滚动），
REM 本脚本不重定向 stdout 也能留得下日志——不要再依赖 stdout 重定向。
REM ============================================================================
setlocal

set "JAR_PATH=devTools-7.0.0.jar"
set "HEAP=-Xmx6g"
set "LOG_DIR=%USERPROFILE%\.hisi-devtool\logs"

REM 日志目录必须先建：目录不存在时 JVM 参数里的文件写不进去（老进程 stdout 重定向失败的同款教训）
if not exist "%LOG_DIR%" mkdir "%LOG_DIR%"

REM JDK 9+：-Xlog 统一日志语法；JDK 8 请改回 -Xloggc:%LOG_DIR%\gc.log -XX:+PrintGCDetails
set "GC_OPTS=-Xlog:gc*:file=%LOG_DIR%\gc.log:time,uptime,level,tags:filecount=5,filesize=50m"
set "OOM_OPTS=-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=%LOG_DIR%\ -XX:+ExitOnOutOfMemoryError"

echo [start] 启动后端: %JAR_PATH%  heap=%HEAP%  logs=%LOG_DIR%
java %HEAP% %GC_OPTS% %OOM_OPTS% -jar "%JAR_PATH%"

endlocal
