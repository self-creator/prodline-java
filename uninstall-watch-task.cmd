@echo off
rem remove the prodline watch sentinel task (ASCII only + CRLF)
schtasks /end /tn PRODLINE_Watch >nul 2>&1
schtasks /delete /f /tn PRODLINE_Watch
if errorlevel 1 (
  echo [uninstall] task PRODLINE_Watch not found or delete failed.
  exit /b 1
)
echo [uninstall] OK - task PRODLINE_Watch removed.
exit /b 0
