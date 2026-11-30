@echo off
chcp 65001 >nul
title Controller Bridge
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo First start: setting up the Python environment ...
    py -3 -m venv .venv 2>nul || python -m venv .venv
    if not exist ".venv\Scripts\python.exe" (
        echo.
        echo Python 3 was not found. Please install it: https://www.python.org/downloads/
        pause
        exit /b 1
    )
    ".venv\Scripts\python.exe" -m pip install --disable-pip-version-check -r pc\requirements.txt
    if errorlevel 1 (
        rmdir /s /q .venv
        echo.
        echo Installation failed.
        pause
        exit /b 1
    )
)

".venv\Scripts\python.exe" "pc\controller_bruecke.py"
pause
