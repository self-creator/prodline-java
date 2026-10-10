#!/usr/bin/env bash
# 编译 + 自检（守卫必须被验证；改了必须实跑）
set -e
cd "$(dirname "$0")"
find src -name "*.java" > build.sources.txt
rm -rf out
mkdir -p out
# -J-Duser.language=en：编译错误强制英文（中文 GBK 报错在 agent/管道里读不出，排查盲区）
javac -J-Duser.language=en -J-Duser.country=US -encoding UTF-8 -cp "lib/cordis4j-core-0.4.2.jar" -d out @build.sources.txt
echo "[build] 编译 OK"
mkdir -p out/flows && cp -R flows/. out/flows/   # 幂等：out/flows 已存在时不会拷成子目录
echo "[build] 标准编排资产已入 out/flows（$(ls out/flows | wc -l | tr -d ' ') 条）"
mkdir -p out/profiles/templates && cp -R profiles/templates/. out/profiles/templates/
echo "[build] 标准模板已入 out/profiles/templates（$(ls out/profiles/templates/*.json 2>/dev/null | wc -l | tr -d ' ') 份）"
java -Dprodline.ffmpeg="D:/soft/ffmpeg/ffmpeg.exe" -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main selftest
