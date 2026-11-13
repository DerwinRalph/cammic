@echo off
rem Starts the Network Mic receiver without a console window.
cd /d "%~dp0"
if not exist ".venv\Scripts\pythonw.exe" (
    echo Setting up for the first run...
    python -m venv .venv || goto :fail
    .venv\Scripts\python -m pip install -q -r requirements.txt || goto :fail
)
start "" ".venv\Scripts\pythonw.exe" network_mic.py
exit /b

:fail
echo Setup failed. Is Python installed and on PATH?
pause
