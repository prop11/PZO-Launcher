@echo off
setlocal DisableDelayedExpansion
if not exist "%~dp0pzo_windows_setup.ps1" goto extract
if not exist "%~dp0pzo_windows_core.ps1" goto extract
if not exist "%~dp0pzo_windows_setup.xaml" goto extract

rem This window stays open on an error, so the script does not have to
set "PZO_SETUP_BAT=1"
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -STA -File "%~dp0pzo_windows_setup.ps1" %*
if not errorlevel 1 exit /b 0
if not "%~1"=="" exit /b 1
echo.
echo PZO Setup could not start. See the error above.
echo If Windows blocked a file, delete this folder, right-click PZO-Setup.zip,
echo choose Properties, tick Unblock, click OK, then Extract All again.
echo Still stuck? Post a picture of this window in the PZO Discord.
pause
exit /b 1

:extract
echo Right-click PZO-Setup.zip, choose Properties, tick Unblock and click OK.
echo Then right-click it again and choose Extract All.
echo Open the extracted folder, then double-click install.bat.
if "%~1"=="" pause
exit /b 1
