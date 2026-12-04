@echo off
setlocal
set "PYTHON_MANAGER_AUTOMATIC_INSTALL=false"
set "PYLAUNCHER_ALLOW_INSTALL="
set "PYLAUNCHER_ALWAYS_INSTALL="
set "PYLAUNCHER_DRYRUN="
cd /d "%~dp0"
if errorlevel 1 goto location_error
where py.exe >nul 2>nul
if errorlevel 1 goto try_python
py -3 -I -S -c "import sys,asyncio,ssl; sys.exit(0 if sys.version_info >= (3,11) and hasattr(asyncio,'timeout') else 1)" >nul 2>nul
if not errorlevel 1 goto launch_py
:try_python
where python.exe >nul 2>nul
if errorlevel 1 goto missing_python
python -I -S -c "import sys,asyncio,ssl; sys.exit(0 if sys.version_info >= (3,11) and hasattr(asyncio,'timeout') else 1)" >nul 2>nul
if not errorlevel 1 goto launch_python
:missing_python
echo LocalShare requires a working Python 3.11 or newer with asyncio and SSL.
echo Python is missing, too old, or incomplete. Detected commands:
py -3 --version 2>nul
python --version 2>nul
echo Install or repair Python from https://www.python.org/downloads/windows/
echo Enable the Python launcher or add Python to PATH, then run start.cmd again.
pause
exit /b 1
:location_error
echo Could not open the LocalShare folder. Extract the complete ZIP into a writable folder.
pause
exit /b 1
:launch_py
py -3 -I -S scripts\launch.py %*
goto finish
:launch_python
python -I -S scripts\launch.py %*
:finish
set "LOCALSHARE_EXIT=%errorlevel%"
if not "%LOCALSHARE_EXIT%"=="0" pause
exit /b %LOCALSHARE_EXIT%
