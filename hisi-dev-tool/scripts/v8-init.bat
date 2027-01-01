@echo off
rem v8 data initializer: source Neo4j/SQLite -> empty target Neo4j/SQLite with path-to-id rewrite.
rem Set HISI_JAR or pass --jar <path> to select the backend executable jar.
setlocal enabledelayedexpansion

set "SCRIPT_DIR=%~dp0"
set "HISI_DIR=%SCRIPT_DIR%.."
set "JAR=%HISI_JAR%"
set "ARGS="

:parse
if "%~1"=="" goto parsed
if "%~1"=="--jar" (
  set "JAR=%~2"
  shift
  shift
  goto parse
)
set "RAW=%~1"
if "!RAW:~0,6!"=="--jar=" (
  set "JAR=!RAW:~6!"
  shift
  goto parse
)
set "ARGS=%ARGS% %1"
shift
goto parse

:parsed
if not defined JAR (
  for /f "delims=" %%f in ('dir /b /o-d "%HISI_DIR%\target\devTools-*.jar" 2^>nul') do (
    echo %%f | findstr /i /v "sources original javadoc" >nul && (
      if not defined JAR set "JAR=%HISI_DIR%\target\%%f"
    )
  )
)
if not defined JAR (
  echo [v8-init] backend jar not found. Build with mvn package or set HISI_JAR / --jar.
  exit /b 2
)
if not exist "%JAR%" (
  echo [v8-init] jar not found: %JAR%
  exit /b 2
)

if defined JAVA_HOME (
  set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
) else (
  set "JAVA_EXE=java"
)

"%JAVA_EXE%" -Dloader.main=com.huawei.hisi.v8.V8DataInitializer -cp "%JAR%" org.springframework.boot.loader.launch.PropertiesLauncher %ARGS%
exit /b %ERRORLEVEL%
