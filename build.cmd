@echo off
cd /d %~dp0
dir /s /b src\*.java > build.sources.txt
if exist out rmdir /s /q out
mkdir out
javac -J-Duser.language=en -J-Duser.country=US -encoding UTF-8 -cp lib\cordis4j-core-0.4.2.jar -d out @build.sources.txt
echo [build] 编译 OK
xcopy /I /Y /Q flows out\flows >nul
echo [build] 标准编排资产已入 out\flows
java -Dprodline.ffmpeg="D:\soft\ffmpeg\ffmpeg.exe" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "out;lib\cordis4j-core-0.4.2.jar" prodline.Main selftest
