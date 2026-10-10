# 标准工作流配置模板说明（profiles/templates/）

> 2026-10-09 定。**新项目接入不再手写整个 profile**：按下面三步走，固定项已默认配好，只填 `<必填:...>` 占位。

## 快速上手（三步）

```bash
# ① 生成模板副本（自动列出全部待填项）
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main template --flow novel-adapt \
     --out "<项目根>/产线/_project_data/<验收目录>/profile.json"

# ② 把副本里全部 <必填:...> 换成真实值（<按本机改:...> 视机器情况确认）
#    然后体检（OK=路径在位；MISS=没填或路径不对——逐项补齐）
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main doctor --profile <profile.json>

# ③ dry-run 验 18 阶段解析 → 实跑
prodline.Main run --profile <profile.json> --dry-run
prodline.Main run --profile <profile.json> --fresh
```

## 模板一：novel-adapt/v1（小说改编出片主链，17 必经阶段 + g4）

链路：source→graph→g0→boot→preflight→gen→g1→**accept**→qc→muxaudio→assemble→upscale→normalize→srcheck→**subtitle→burn**→final（+g4）。

### 必填项（替换 `<必填:...>`）

| 键 | 填什么 | 说明 |
| --- | --- | --- |
| flow.args.gen.prefix | `ep01/e01_s` 形态 | 产物前缀（含 ComfyUI output 下子目录）；**换前缀=强制全量重出**（skipExisting 按文件判重） |
| flow.args.gen.seedBase | 整数 | 每镜 seed=seedBase×100+镜号；某镜口型/画面不过就整体换新重摇 |
| flow.args.gen.refMap | JSON 对象 | 键=分镜 `shot_id`，值=ComfyUI input 下参考图相对路径 |
| paths.projectRoot / novelEvents / storyboard / charCardDir / sceneLibDir / h3Template | 项目路径 | h3Template=$VAR 两段式工作流模板；storyboard 的 `lines` 是台词真值（进 prompt+验收对账） |
| paths.comfyOutputDir / clipsDir / clipPrefix | 产物目录 | clipPrefix 与 gen.prefix 最后一段一致 |
| paths.qcScript / mixAudioScript | 脚本路径 | 逐帧监测 / 音轨搬运（纯路径入参的通用脚本，可跨项目共享一份） |
| paths.edl / mixedAudio / assembledRaw / assembledSr / expectedFinal | 中间产物落点 | 建议 `_delivery/` 下规范命名 |
| paths.acceptWork / acceptJson / acceptMd | 验收落点 | 建议目录 `_accept_tmp` / `_delivery/分镜验收单.{json,md}` |
| paths.subtitleTimeline / subtitleSrt / expectedFinalSubtitled | 字幕落点 | 验收 PASS 后自动建 SRT 并烧录字幕版 |
| paths.charRefsDir | ComfyUI input 参考图目录 | g4 参考图门禁扫描用 |

### 已默认配好（一般不用动）

| 项 | 默认 | 谁在管 |
| --- | --- | --- |
| boot 门禁三件套 | `--disable-mmap --disable-fast-disk --high-ram`（必填校验）+ 禁 `--lowvram,--novram,--cpu` | drama 插件缺省，**flow 里不显式传**（单一事实源）；32G 低配机降级才在 profile 显式留痕 |
| gen.injectLines | true | 台词逐字进 prompt（无 lines 的镜零影响） |
| 验收阈值 | whisper base/cpu、相似度 ≥0.4、口型 ±1 帧、脸帧 ≥0.6 | shot_accept/gate_lipsync 缺省；无台词镜自动豁免台词校验（SKIP） |
| gateScript / gatePython | qc-gate/gate_lipsync.py + LatentSync venv python | insightface 装在 LatentSync venv，ComfyUI venv 没有 |
| 双版本后缀 | `_00001.mp4` / `_00001-audio.mp4` | H3 原生约定：主文件无声母版、-audio 版带台词+环境音 |
| 超分/规整/交付规格 | comfy 4x → 30fps/≥5500kbps/1080x1920 | flow 内置（burn 烧录用 crf 16 保码率，音轨 copy） |
| preflight 配置预检 | 模板可解析+变量在位+音频接入视频容器+双后缀不同名 | drama 插件缺省，gen 前必过 |

### `<按本机改:...>`（换机器时确认）

`python`（默认 ComfyUI venv）、`ffmpeg`、`gatePython`（LatentSync venv）、upscale 脚本目录（默认能力仓库路径）。这些是本机基准值，跨机迁移时逐项确认。

## 资产边界（2026-10-09 用户规则）

**除 `flows/` 标准流外，项目自设计的工作流一律留在项目侧 `产线/_project_data/`，不提交远程仓库。** 本模板生成出的 profile 也属项目侧资产——随项目走，不进引擎仓库。判定标准：跨项目复用 + `@paths` 全参数化 + 零项目硬编码 ⇒ 才有资格升级为标准流。

## 常见坑（实战换来的）

1. **改了 flow/模板必跑 `bash build.sh`**——out/flows 是构建拷贝，改源不重建=静默跑旧编排（有漂移哨兵提醒但别依赖它）。
2. **换前缀才能强制重出**：skipExisting=true 时同前缀旧文件在位就跳过；重出某几镜用 `--only 1,3` 或换前缀。
3. **验收 FAIL 会拦住 subtitle/burn**（fail-closed）——不给不合格成片烧字幕；修完判据用 `run --continue` 接台账续跑。
4. **中文路径安全**：验收中间产物目录含中文没问题（gate_lipsync 已做 Unicode 写盘+全链落盘校验）；但换新脚本接入时留意 OpenCV `imwrite/imread` 的非 ASCII 路径坑。
5. **内存杠杆是机判项**：ComfyUI 必须带三件套启动（boot 门禁逐 token 核命令行），缺任一 run 直接 FAIL——重启参考 `start_comfyui.bat`。
