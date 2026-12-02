@echo off
rem Builds NetworkCamera.dll with the Microsoft C++ Build Tools.
setlocal
cd /d "%~dp0"
set "VSWHERE=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe"
for /f "usebackq delims=" %%i in (`"%VSWHERE%" -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath`) do set "VS=%%i"
if not defined VS echo Microsoft C++ Build Tools not found & exit /b 1
call "%VS%\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
if not exist build mkdir build
rem /MT: no C++ runtime DLL to install next to it.
cl /nologo /std:c++17 /O2 /W4 /wd4100 /EHsc /MT /LD /DUNICODE /D_UNICODE /DNTDDI_VERSION=0x0A00000C /D_WIN32_WINNT=0x0A00 ^
   /Fobuild\ /Febuild\NetworkCamera.dll vcam.cpp /link /DEF:vcam.def ^
   mfplat.lib mf.lib mfuuid.lib mfsensorgroup.lib ole32.lib advapi32.lib propsys.lib ksuser.lib runtimeobject.lib
