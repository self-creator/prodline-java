@echo off
rem ============================================================
rem  prodline-java build: compile -> copy flows -> selftest
rem
rem  2026-10-04 fixed. The previous version was LF-only with UTF-8
rem  Chinese inside, and had no error checking at all:
rem    * cmd.exe expects CRLF in .bat/.cmd; with LF-only it drops
rem      leading characters per line, so `javac ...` never actually
rem      ran and the build silently produced nothing.
rem    * UTF-8 Chinese read as GBK turned echo lines into mojibake.
rem    * with no `if errorlevel` guard the script still exited 0,
rem      because the last command (selftest) passed on STALE classes
rem      -- a silent false green: it looked compiled but was not.
rem  Therefore: CRLF line endings, ASCII only, every step guarded,
rem  and a non-zero exit whenever anything upstream fails.
rem ============================================================
setlocal
pushd "%~dp0"

set "JAR=lib\cordis4j-core-0.4.2.jar"
if not exist "%JAR%" (
  echo [build] FAILED: missing %JAR%
  goto :fail
)

echo [build] 1/4  generate source list
dir /s /b src\*.java > build.sources.txt
if errorlevel 1 (
  echo [build] FAILED: dir /s /b src\*.java
  goto :fail
)
for /f %%n in ('find /c /v "" ^< build.sources.txt') do set "NSRC=%%n"
if not defined NSRC (
  echo [build] FAILED: empty source list
  goto :fail
)
echo [build]      sources = %NSRC%

echo [build] 2/4  javac
if exist out rmdir /s /q out
if exist out (
  echo [build] FAILED: cannot remove out\ - is a run still holding it?
  goto :fail
)
mkdir out
if errorlevel 1 (
  echo [build] FAILED: cannot create out\
  goto :fail
)
javac -J-Duser.language=en -J-Duser.country=US -encoding UTF-8 -cp "%JAR%" -d out @build.sources.txt
if errorlevel 1 (
  echo [build] FAILED: javac returned non-zero - source did NOT compile
  goto :fail
)

echo [build] 3/4  copy flows to out\flows
xcopy /I /Y /Q flows out\flows >nul
if errorlevel 1 (
  echo [build] FAILED: xcopy flows out\flows
  goto :fail
)

echo [build] 4/4  selftest
java -Dprodline.ffmpeg="D:\soft\ffmpeg\ffmpeg.exe" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "out;%JAR%" prodline.Main selftest
if errorlevel 1 (
  echo [build] FAILED: selftest returned non-zero
  goto :fail
)

echo [build] OK
popd
endlocal
exit /b 0

:fail
echo [build] ABORTED -- downstream steps were not run.
popd
endlocal
exit /b 1
