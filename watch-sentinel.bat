@echo off
rem prodline watch sentinel launcher (Task Scheduler calls this every 10 min).
rem ASCII only + CRLF. Short-lived process: exits immediately when there is
rem no unfinished run -- no idle resident process, ever.
rem Reads watch-plan.local.txt (runtime armed jobs, git-ignored). If that
rem file does not exist the sentinel treats the list as empty and exits 0.
setlocal
cd /d "%~dp0"
set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not exist "%JAVA_EXE%" set "JAVA_EXE=D:\soft\jdk-21\bin\java.exe"
if not exist "%JAVA_EXE%" (
  echo [sentinel] java.exe not found - set JAVA_HOME or edit this file.
  exit /b 1
)
"%JAVA_EXE%" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp out;lib\cordis4j-core-0.4.2.jar prodline.Main watch --ensure --gpuIdleLimit 30 --plan watch-plan.local.txt >> watch-task.log 2>&1
endlocal
exit /b 0
