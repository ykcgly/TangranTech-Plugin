@echo off
chcp 65001 >nul
cd /d "%~dp0"

set "JAVA_HOME=C:\Program Files\Java\jdk-21.0.12"
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo [错误] 找不到 JDK：%JAVA_HOME%
    echo         请修改本文件里的 JAVA_HOME 路径
    pause
    exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"

call gradlew.bat build --no-daemon --console=plain
echo.

if exist build\libs\*.jar (
    echo ===== 构建成功 =====
    for %%f in (build\libs\*.jar) do echo   %%~nxf   %%~zf 字节
    echo   完整路径：%~dp0build\libs\
) else (
    echo ===== 构建失败，请看上面的错误 =====
)

pause
