#!/bin/bash
set +e
cd /d/project/code/prodline-java
LOG=/d/project/code/prodline-java/runs/_ep01_s07_reroll.log
S07=/d/soft/ComfyUI/output/prodline27/EP01_s07_00001.mp4
S27=/d/soft/ComfyUI/output/prodline27/EP01_s27_00001.mp4
echo "[rerender_s07 $(date +%H:%M:%S)] 启动：01-07 剑尖点印（修复断剑伪影）重出" >> "$LOG"
# 等原批次完全结束（s27 产出且队列空）；若 ComfyUI 未起则无批次可等，直接进拉起流程
for i in $(seq 1 30); do
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 --noproxy '*' http://127.0.0.1:8188/ 2>/dev/null)
  if [ "$code" != "200" ]; then echo "[rerender_s07] ComfyUI 未起，无批次可等，直接进入拉起流程" >> "$LOG"; break; fi
  if [ -f "$S27" ]; then
    runn=$(curl -s --noproxy '*' --max-time 10 "http://127.0.0.1:8188/queue" 2>/dev/null | /c/Users/Administrator/.workbuddy/binaries/python/versions/3.13.12/python.exe -c "import sys,json;print(len(json.load(sys.stdin).get('queue_running',[])))" 2>/dev/null)
    if [ "$runn" = "0" ]; then echo "[rerender_s07] 队列空，开始" >> "$LOG"; break; fi
  fi
  sleep 20
done
# 确保 ComfyUI 在
code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 http://127.0.0.1:8188/ 2>/dev/null)
if [ "$code" != "200" ]; then
  echo "[rerender_s07] 8188 未就绪，拉起 ComfyUI" >> "$LOG"
  export PATH="/d/soft/ffmpeg8-shared/bin:$PATH"; export KMP_DUPLICATE_LIB_OK=TRUE
  ( cd /d/soft/ComfyUI && nohup /d/soft/ComfyUI/venv/Scripts/python.exe main.py --windows-standalone-build --disable-metadata > /d/soft/ComfyUI/_comfy_reroll.log 2>&1 & )
  for j in $(seq 1 40); do c=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 http://127.0.0.1:8188/ 2>/dev/null); [ "$c" = "200" ] && break; sleep 10; done
fi
# 删 s07 旧产物（触发重渲；01-07 已是修复版 prompt）
rm -f /d/soft/ComfyUI/output/prodline27/EP01_s07_00001.mp4 /d/soft/ComfyUI/output/prodline27/EP01_s07_00001-audio.mp4 /d/soft/ComfyUI/output/prodline27/EP01_s07_00001.png
echo "[rerender_s07] 已删 s07 旧产物，提交 --continue (seedBase=20261207)" >> "$LOG"
J="/d/soft/jdk-21/bin/java.exe"
nohup "$J" -Dfile.encoding=UTF-8 -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main run --profile "D:/project/novel/不归伞-男频版/产线/_project_data/prodline-ep01-h3.v42.json" --continue --seedBase 20261207 >> "$LOG" 2>&1 &
JPID=$!
echo "[rerender_s07] java pid=$JPID" >> "$LOG"
for k in $(seq 1 120); do
  if [ -f "$S07" ]; then echo "[rerender_s07] s07 重出完成 (wait=$k)" >> "$LOG"; break; fi
  sleep 30
done
echo "[rerender_s07] SCRIPT DONE" >> "$LOG"
