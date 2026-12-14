@echo off
setlocal
cd /d "%~dp0"
set "CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if not exist "%CSC%" (
  echo Missing 64-bit .NET Framework compiler.
  exit /b 1
)
where node.exe >nul 2>nul || exit /b 1
for %%F in (*.mjs) do node --check "%%F" || exit /b 1
"%CSC%" /nologo /target:winexe /out:Manyu.exe Tray.cs
exit /b %errorlevel%
