@echo off
rem ============================================================
rem  install prodline watch sentinel as a Task Scheduler job.
rem  Host = Task Scheduler service (svchost), NOT the agent
rem  process tree -- so it survives closing WorkBuddy / the
rem  sandbox session. This is the ONLY one-time manual step;
rem  afterwards the whole lifecycle is automatic:
rem    - append absolute profile paths to watch-plan.local.txt
rem      (agent can do it) -> sentinel picks them up within 10 min
rem    - no unfinished run -> sentinel exits at once (no idle process)
rem  ASCII only + CRLF (cmd.exe parses both strictly).
rem ============================================================
setlocal
set "ROOT=D:\project\code\prodline-java"
schtasks /create /f /tn PRODLINE_Watch /sc MINUTE /mo 10 /tr "cmd /c %ROOT%\watch-sentinel.bat"
if errorlevel 1 (
  echo [install] FAILED to create scheduled task PRODLINE_Watch
  exit /b 1
)
schtasks /run /tn PRODLINE_Watch
echo [install] OK - task PRODLINE_Watch created (every 10 min) and triggered once.
echo [install] task list : %ROOT%\watch-plan.local.txt   one absolute profile path per line
echo [install] log       : %ROOT%\watch-task.log
echo [install] verify    : the sentinel java process ancestry must trace to svchost ^(Task Scheduler^)
endlocal
exit /b 0
