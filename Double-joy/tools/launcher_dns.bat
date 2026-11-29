@echo off
REM Launch DNS interceptor (no root). Redirects the game host to the capture proxy.
REM Requires administrator rights (port 53). Leave this window open while capturing.

title DNS interceptor

cd /d "%~dp0"

REM Check administrator rights
net session >nul 2>&1
if %errorlevel% neq 0 (
    echo [launcher] Administrator rights required.
    echo [launcher] Right-click this .bat and choose "Run as administrator".
    echo.
    pause
    exit /b 1
)

echo [launcher] Starting DNS interceptor...
echo [launcher] Host: puzzles-gate-glb.37games.com -> 10.0.2.2
echo [launcher] Leave this window open while capturing.
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dns_intercept.ps1" %*

REM If PowerShell exits unexpectedly, keep the window so you can read what happened.
echo.
echo [launcher] DNS interceptor stopped.
pause
