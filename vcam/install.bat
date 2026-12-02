@echo off
rem Run as administrator. Installs (or with /u removes) the Network Camera DLL.
setlocal
set "DEST=%ProgramFiles%\NetworkMic"
if /i "%~1"=="/u" goto :remove
rem The camera service may still hold an older copy open.
net stop FrameServerMonitor >nul 2>&1
net stop FrameServer >nul 2>&1
if not exist "%DEST%" mkdir "%DEST%"
copy /y "%~dp0build\NetworkCamera.dll" "%DEST%\" >nul || exit /b 1
"%SystemRoot%\System32\regsvr32.exe" /s "%DEST%\NetworkCamera.dll"
exit /b %errorlevel%

:remove
"%SystemRoot%\System32\regsvr32.exe" /s /u "%DEST%\NetworkCamera.dll"
net stop FrameServerMonitor >nul 2>&1
net stop FrameServer >nul 2>&1
del "%DEST%\NetworkCamera.dll"
rmdir "%DEST%" 2>nul
exit /b 0
