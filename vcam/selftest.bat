@echo off
rem Builds the DLL and tests it without installing it.
setlocal
cd /d "%~dp0"
call "%~dp0build.bat" || exit /b 1
for /f "usebackq delims=" %%i in (`"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe" -latest -products * -property installationPath`) do call "%%i\VC\Auxiliary\Build\vcvars64.bat" >nul
cl /nologo /std:c++17 /O2 /EHsc /MT /Fobuild\ /Febuild\selftest.exe selftest.cpp /link mfplat.lib mfreadwrite.lib mfuuid.lib ole32.lib || exit /b 1
"%~dp0build\selftest.exe"
