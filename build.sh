#!/usr/bin/env bash
# 编译 + 自检（守卫必须被验证；改了必须实跑）
set -e
cd "$(dirname "$0")"
find src -name "*.java" > build.sources.txt
rm -rf out
mkdir -p out
javac -encoding UTF-8 -cp "lib/cordis4j-core-0.4.2.jar" -d out @build.sources.txt
echo "[build] 编译 OK"
cp -R flows out/flows
echo "[build] 标准编排资产已入 out/flows（$(ls out/flows | wc -l | tr -d ' ') 条）"
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main selftest
