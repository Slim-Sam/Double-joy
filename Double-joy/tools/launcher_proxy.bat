@echo off
REM Запуск прокси-каптура (Windows, без Python)
REM Закройте это окно, чтобы остановить прокси.
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tcp_capture_proxy.ps1" %*
