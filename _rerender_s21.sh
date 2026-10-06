#!/bash
set +e
cd /d/project/code/prodline-java
LOG=/d/project/code/prodline-java/runs/_ep01_s21_reroll.log
S27=/d/soft/ComfyUI/output/prodline27/EP01_s27_00001.mp4
echo "[rerender_s21] 等待批次完成(s27产出且队列空) ..." >> "$LOG"
for i in $(seq 1 220); do
  if [ -f "$S27" ]; then
    runn=$(curl -s --noproxy '*' --max-time 10 "http://127.0.0.1:8188/queue" 2>/dev/null | /c/Users/Administrator/.workbuddy/binaries/python/versions/3.13.12/python.exe -c "import sys,json;print(len(json.load(sys.stdin).get('queue_running',[])))" 2>/dev/null)
    if [ "$runn" = "0" ]; then echo "[rerender_s21] 批次完成，开始重出 s21 (iter=$i)" >> "$LOG"; break; fi
  fi
  sleep 60
done
# 确保 ComfyUI 在
code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 http://127.0.0.1:8188/ 2>/dev/null)
if [ "$code" != "200" ]; then
  echo "[rerender_s21] 8188 未就绪，拉起 ComfyUI" >> "$LOG"
  export PATH="/d/soft/ffmpeg8-shared/bin:$PATH"; export KMP_DUPLICATE_LIB_OK=TRUE
  ( cd /d/soft/ComfyUI && nohup ./venv/Scripts/python.exe main.py --windows-standalone-build --disable-metadata > /d/soft/ComfyUI/_comfy_reroll.log 2>&1 & )
  for j in $(seq 1 40); do c=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 http://127.0.0.1:8188/ 2>/dev/null); [ "$c" = "200" ] && break; sleep 10; done
fi
# 删 s21 旧产物（触发重渲）
rm -f /d/soft/ComfyUI/output/prodline27/EP01_s21_00001.mp4 /d/soft/ComfyUI/output/prodline27/EP01_s21_00001-audio.mp4 /d/soft/ComfyUI/output/prodline27/EP01_s21_00001.png
echo "[rerender_s21] 已删 s21 旧产物，提交 --continue (seedBase=20261099) ..." >> "$LOG"
J="/d/soft/jdk-21/bin/java.exe"
nohup "$J" -Dfile.encoding=UTF-8 -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main run --profile "D:/project/novel/不归伞-男频版/产线/_project_data/prodline-ep01-h3.v42.json" --continue --seedBase 20261099 >> "$LOG" 2>&1 &
JPID=$!
echo "[rerender_s21] java pid=$JPID" >> "$LOG"
for k in $(seq 1 60); do
  if [ -f /d/soft/ComfyUI/output/prodline27/EP01_s21_00001.mp4 ]; then echo "[rerender_s21] s21 重出完成 (wait=$k)" >> "$LOG"; break; fi
  sleep 30
done
echo "[rerender_s21] TASK DONE" >> "$LOG"
