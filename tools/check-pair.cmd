@echo off
chcp 65001 >nul
cd /d "%~dp0"
python -X utf8 -B check_pair.py %*
set "pair_result=%errorlevel%"
pause
exit /b %pair_result%
