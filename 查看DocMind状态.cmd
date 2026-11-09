@echo off
chcp 65001 >nul
wsl.exe -d Ubuntu --cd "%~dp0." --exec bash ./status-local.sh
if errorlevel 1 (
 echo.
 echo 操作未完成，请查看本地运行说明和服务日志。
)
pause
