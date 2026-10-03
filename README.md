# prodline-java —— 事件驱动的产线工作流（能力插件化）

> 把散落的能力收拢成**可插拔插件 + 项目级 profile + 事件通知驱动的工作流**。  
> 内核用现成的 [cordis4j](https://github.com/1na-ko/cordis4j)（MIT，JDK21，零第三方依赖）。  
> **不动现有产线**：Python 脚本（v41_drama.py 等）原样保留，本产线只做编排与门禁。

```
┌────────────────────────────────────────────────────────────────┐
│ 项目 profile（产线/_project_data/prodline-ep1.json）             │
│   路径 / runTag / 规格 / 门禁阈值 / workflow.stages(事件等待关系) │
└──────────────┬─────────────────────────────────────────────────┘
               ▼
┌─ kernel ────────────────────────────────┐  ┌─ workflow ──────────────────────────┐
│ CapabilityLoader（拓扑排序/失败隔离）    │  │ WorkflowEngine（事件通知驱动状态机）  │
│ EventBus（单线程分发,通配订阅,线程断言）  │◄─│ Ledger（意图先落/结果后补/异常判定）  │
│ CapabilityContext（cordis4j 服务容器）   │  └─────────────────────────────────────┘
└──────────────┬──────────────────────────┘
               ▼ capability 插件（一个能力 = 一个类）
   ledger │ exec │ v41(包装现有Python产线) │ gates(G1/G2/G3) │ archive
```

## 目录

```
prodline-java/
├── build.sh / build.cmd        编译 + 跑自检（改了必须实跑）
├── lib/cordis4j-core-0.4.2.jar 内核
├── profiles/example-ep.json    通用示例 profile（占位路径）
├── src/prodline/
│   ├── Main.java               CLI: list / selftest / doctor / run / verify
│   ├── kernel/                 装载器 / 事件总线 / 上下文 / 插件接口
│   ├── workflow/               工作流引擎 / 台账
│   ├── plugins/                能力插件（ledger/exec/v41/gates/edit/tomato/scaffold/archive）
│   ├── selftest/SelfTest.java  11 项自检（零 GPU/零网络/零子进程）
│   └── util/                   Json(手写) / Proc(ffmpeg 实测/MD5)
```

## 🚀 新手指南：从一个创意到成片，你要做的其实很少

> 原则：**你只做三件事——拍板、投喂、验收**。其余全部由 agent ＋ 产线自动完成，每一关都有证据留痕。

### 第 0 步 · 开项目（一次性，1 分钟）

你说一句创意（例："写个守灯人题材的男频漫剧"），agent 会：

```bash
prodline init --projectRoot "<父目录>/<新项目>" --slug <ascii名>
```

→ 自动生成**标准目录**（编剧/分镜/角色卡/场景库/配音/成片…）＋守护三件套。  
→ **你只做一件事**：双击生成的 `install_task_<slug>.cmd`（装 10 分钟巡检，服务死了自动拉起）。

### 流程 A · 写小说（你出创意，门禁保质量）

| 谁     | 做什么                                                                                          |
| ----- | -------------------------------------------------------------------------------------------- |
| **你** | 拍板题材/书名/大纲方向；验收成稿                                                                            |
| agent | 调研选题 → 立细纲与台账 → 逐章写正文 → 每写完跑一次 `prodline run --profile 产线/_project_data/prodline-novel.json` |
| 产线    | **tomato 四门禁自动把关**：字数（番茄含符口径）/污染（术语泄漏·对读者喊话）/章末钩子/切片日额度 → 全绿才生成 `上传件/`（按日切片）与 `阅读件/`（全本）     |
| 你拿到的  | `上传件/*.md` 直接传平台；`阅读件/` 供审查；红灯=agent 修完重跑，坏章节进不了切片                                           |

### 流程 B · 漫剧出片（你投喂图，门禁保成片）

| 谁     | 做什么                                                                                                                                                               |
| ----- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **你** | 在豆包/即梦按提示词清单出**定妆照与场景图**，丢进 `角色图库/`；验收成片                                                                                                                          |
| agent | 验收归档（终选进 `角色卡/`、`场景库/`，带字道具出无字底图本地刻）→ 写 `分镜/storyboard-ep1.json` ＋ `剪辑单.json` ＋ profile                                                                           |
| 产线    | `prodline run` 一键：**G0 分镜前置门禁**（锚点/素材齐备，不烧卡先拦）→ 逐镜生成 → G1 时长对账 → G4 引用图 → 混音 → G2 音段核验 → 按剪辑单拼接 → **G3 成片硬门禁**（音画差≤0.5s/分辨率/素材版本戳）→ 成片自动落 `成片/EP1/`、混音落 `配音/EP1/` |
| 你拿到的  | 成片 mp4 ＋ HTML 看板 ＋ verify 报告（含"本次没证明什么"）；任一门禁红 = 不出片，agent 修完重跑（断点续跑，不重出全片）                                                                                       |

### 常用命令（就这五条）

```bash
prodline init   --projectRoot <根> --slug <名>   # 新项目一键接入
prodline run    --profile <p.json>               # 跑一次工作流（会触发真实生产）
prodline verify --profile <p.json> --runDir <…>  # 交付总闸（含"本次没证明什么"）
prodline board  --profile <p.json> --runDir <…>  # 生成 HTML 看板
prodline list / selftest / doctor                # 看能力 / 自检 / 体检配置
```

> 换平台（番茄→其他平台 / 即梦→其他视频源）：**复制一份 profile 换门禁 action 与路径即可，引擎不动**。细则见文末 61/62 号文档链接。

## 三分钟上手

```bash
# 1) 编译并自检（任何改动后必须重跑；11 项全绿才许用）
bash build.sh

# 2) 看有哪些能力
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main list

# 3) 项目配置体检（路径/服务是否就位）
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main doctor --profile <项目>/产线/_project_data/prodline-ep1.json

# 4) 跑一次工作流（会触发真实 GPU 生产！）
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main run --profile <...>/prodline-ep1.json
#    断点续跑: --fromStage audio（之前的 stage 记 assumed-pass）或 --skip gen,g1
#    只跑一段:  --only g0（调试门禁；其余 stage 记 SKIP 让路，waits 链不断）
#    零副作用演练: --dry-run（不建 runDir 不写台账——验证动作注册/waits 拓扑并打印计划）

# 5) 交付前总闸（不达标不得交付——EP1 v1 的教训）
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main verify --profile <...> --runDir <runsDir>/<runId>
```

## 🔒 编排是系统资产，项目不得随便改（2026-10-03 新增约束）

> 起因：早期把整个 `workflow.stages` DAG 写在项目 profile 里 → 每个项目抄一份、顺序随便调、  
> 门禁随便拿掉，「标准工作流」退化成人人可改的配置，与手工拼装没有区别。现已收紧：

| 层                                       | 放什么                                                                     | 谁改                   |
| --------------------------------------- | ----------------------------------------------------------------------- | -------------------- |
| **编排结构**（stage DAG／必经阶段／依赖／顺序）          | `flows/<name>.v<n>.json`（仓库内，`_schema: prodline-java/flow-template/v1`） | 改必须走仓库改动＋自检，所有人共用同一份 |
| **项目数据**（paths、runTag、参数微调 `flow.args`） | 项目侧 `产线/_project_data/*.json`                                           | 项目随便填                |

profile 只声明「用哪条流」，编排由引擎注入：

```json
{ "flow": { "name": "trailer", "version": "v1",
            "args": { "postprocess": { "tile": "512" } } } }
```

**守门规则**（`flow.lint`，任一命中即拒绝开工，`flow-drift`）：

| 规则 | 拦什么                                     |
| -- | --------------------------------------- |
| R1 | 缺必经阶段（未跑超分／空放大验收／伪字扫描就出片）               |
| R2 | 凭空新增非白名单阶段（可用标准流的 `extendAllow` 显式开放）   |
| R3 | 同一阶段 action 被改写（把 `exec.run` 换成别的实现）    |
| R4 | 依赖被削弱（删掉 `waits` 绕过前序门禁）                |
| R5 | 顺序漂移（阶段相对次序与标准流不一致）                     |
| R6 | 用了未注册的 action（拼写错误的 action 不得静默变成 SKIP） |

- 查看可用标准编排：`prodline flows`
- 临时用自带编排：**默认拒跑**，须显式 `--allow-adhoc`（会打印 `[GUARD] ACCEPT mode=adhoc warning=…` 留痕）
- 编排也能被调用：`flow.list` / `flow.resolve` / `flow.lint` 三个 action（可作为工作流的阶段）
- ⚠️ 改了 `flows/` 必须重跑 `bash build.sh`（会拷进 `out/flows`）；副本过期时引擎会主动告警，  
  避免「改了编排却静默读到旧版」

## 工作流怎么配（项目侧，一份 JSON）

每个 stage 四要素：`id` / `action`（能力插件注册的 action）/ `args` / `waits`（等待的事件）。  
**事件通知驱动**：引擎在每个 stage 通过后发 `stage.<id>.done`（失败发 `stage.<id>.failed`），  
下游 stage 的 `waits` 写 `["stage.gen.done"]` 即被事件唤醒——没有硬编码顺序。  
action 里也可以用事件总线发自定义事件（如 `gate.g1.passed`），别的 stage 等它即可。

- `args` 里写 `"@paths.shotsDir"` 可引用 profile.paths（同一份路径只存一处）；
- `optional: true` 的 stage 失败 → 降级 SKIP 继续跑（台账留痕）；
- 自定义 stage 不用写 Java：用 `exec` 插件 `{"action":"exec.run","args":{"cmd":[...],"expectExists":[...]}}`；
- 新能力 = 新写一个 `Capability` 实现加进 Main 的清单（一个能力一个类，互不影响）。

## 门禁（58 号文档 §4 的落地）

| 门禁 | action                | 拦什么                                                                                                               |
| -- | --------------------- | ----------------------------------------------------------------------------------------------------------------- |
| G1 | `gates.shotDurations` | 逐镜实测时长落台账（缺镜文件 FAIL；偏差>15% 记账不拦）                                                                                  |
| G2 | `gates.audioSegments` | 音段数量/新旧/命名（旧残留必现形——EP1 音轨混入旧剧声的教训）                                                                                |
| G3 | `gates.final`         | 成片硬门禁：音画时长差≤tolerance、分辨率、字幕存在、**素材版本戳**（分镜表+角色定妆照 md5，防"旧脸进成片"复发）、whisper 台词比对（可选，requireWhisper=true 时缺转写=FAIL） |

**素材版本戳**：首次 G3 通过后，把台账里的 `assetStamp` 回填进 profile 的  
`workflow.stages[g3].args.expectedAssetStamp`；此后任何定妆照/分镜表变动都会被 G3 拦下。

## 内核纪律（为什么这样设计）

1. **fail-closed**：能力装配失败不开工、门禁失败不出片、台账 ABSENT/坏行不读成"没问题"；
2. **意图先落、结果后补**：每个 stage 开跑前写 intent，所有分支补 result——  
   "有开始无结果"是可判定异常；重复结果、孤儿结果同报；
3. **重复注册必报错**：action/服务重名绝不静默覆盖（行为不得依赖装载顺序）；
4. **循环依赖直接报错**；单插件失败被隔离，依赖者连带跳过、无关者照常；
5. **事件分发单线程**：外来线程直接 dispatch 会抛（有反向自检钉住）；
6. **四态结论**：PASS/FAIL/SKIP/ERROR 互异，"什么都没发生"与"一切正常"长得不一样。

## ⚠ 本机环境坑（重要）

**本机 JDK 21（release 元数据 = Microsoft 正版 build）的正则引擎不可信**，稳定复现：  
`Pattern.groupCount()` 不存在；特定 pattern/输入组合（如 `^([0-9]+)_` 匹配 `"12_ab"`）**静默返回 false**  
（量词+下划线组合异常，find() 正常，其余组合多数正常）——极易误判成代码 bug。  
处置：**产线代码零正则**（文件名/ffmpeg 输出全手工解析）；`gates.audioSegments` 用前缀+数字中缀+后缀识别音段；  
SelfTest **T12 是哨兵**（本机预期红，消息已写明是环境问题非代码问题；换干净 JDK 对照即绿）。  
是否重装 JDK：**不必动现有 jdk-21**（prodline 已绕开全部雷区）；需要确定性时并行装 Adoptium JDK 到新目录做对照实验，勿覆盖。

## 门禁一览（G0–G4，全部可单测，见 SelfTest）

| 门禁     | action                 | 拦什么                                                                                                                                    | 时机                     |
| ------ | ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------- | ---------------------- |
| **G0** | `gates.storyboard`     | 分镜质量与素材齐备：角色锚点空/缺 visual/frames<=0/缺 visualBasis(协议v2)/**角色卡·场景库缺图**                                                                   | **gen 之前**（风险前移：不烧卡先拦） |
| **前置** | `gates.requires`       | **创意内容包存在性**（取优自 prodline-capability flow-run "check" 契约）：`requires` 列表任一路径不存在 → FAIL 并**列出全部缺失项**——最便宜的检查放工作流最前，缺剧本/分镜/角色表/定妆照一律不启动后续 | **工作流第一段**             |
| G1     | `gates.shotDurations`  | 逐镜实测时长落台账（缺文件才拦）                                                                                                                       | gen 后                  |
| G4     | `gates.referenceGraph` | 引用合法性：重复 id/悬空角色/越镜/未声明场景                                                                                                              | gen 后                  |
| G2     | `gates.audioSegments`  | 音段数量/新旧/未打标残留                                                                                                                          | audio 后                |
| G3     | `gates.final`          | 成片硬门禁：音画差/分辨率/字幕/素材版本戳/whisper                                                                                                         | 交付前                    |

G0 输出 `storyboardStamp`（分镜 md5），与 G3 的素材版本戳同一思路：**gen 吃的分镜必须和验收时一致**。

## tomato 插件：番茄平台小说门禁（平台判据引擎化）

写小说的默认工作流（项目侧 `产线/_project_data/prodline-novel.json`；换平台=复制 profile 换门禁 action，引擎不动）：

```
g_wc(字数) ─┐
g_pol(污染) ─┼─→ upload(重建日切片) → g_quota(日额度) → reader(全本合成)
g_hook(钩子)─┘
```

| action               | 平台判据（2026-10-02 调研定案）                                                                                                                                     | 失败语义       |
| -------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------- |
| `tomato.wordCount`   | 含符口径（剔空白计数，**章标题计字**）；单章 [1000,50000]、标准 ≥2200                                                                                                            | FAIL       |
| `tomato.pollution`   | 叙述层术语泄漏（17 词黑名单，引号内台词合法；「钩子」带上下文判据——"挂在钩子上的布"不误报）/对读者喊话/**叙述者口呼禁名**（`spokenForbidden`：第一人称叙述者不得出口的名字清单，只拦"我说：…"引语，他人说/文书引用合法——台账禁呼名类硬约束的机判化）；半角引号=排版卫生仅警告 | FAIL       |
| `tomato.chapterHook` | 章末钩子存在性（启发式软指标，requireHook=true 升级 FAIL）                                                                                                                  | 默认 PASS+数据 |
| `tomato.dailyQuota`  | 上传切片 ≤9500 字/份（Lv.0/1 每日额度保守值）                                                                                                                            | FAIL       |
| `tomato.uat`         | **UAT 必检**：`uatDir` 下最新复检报告（文件名含 `reportKeywords`）必须 ① 在位 ② 比正文最新修改新（"有修改必全量复测"铁律）③ 最终结论含 `verdictTerm`（默认"放行"，"不放行"FAIL）。无在位且不过期的复检报告 → 不许重建上传件/交付       | FAIL       |

| `tomato.knowledge` | **专家知识库随插件走**：vendored `knowledge/tomato/`（SKILL.md＋52 份 references 七大组＋22 个诊断脚本）。校验在位并输出资源地图——写作 agent 照单读：开书前 B 组/写正文前 C 组/长篇续航 D 组/运营合规 F·G 组 | PASS（库缺失 FAIL） |  
| `tomato.tool` | 白名单调用 22 个诊断脚本（`tool` 名必须实存且纯 ASCII 标识符；toolArgs 透传），证据进台账 | 退出码非 0 FAIL |

E2E 实证（实测样本 79 章 / 210,278 含符）：knowledge → 三查 PASS → upload 28 份 → quota PASS → reader 合成，工作流 DONE。

## h3native 插件：H3 原生 ComfyUI 线（2026-10-03 基准验证后接入）

```bash
# 项目侧模板（API 字典式 JSON，含 $PROMPT/$SEED/$REF_IMAGE/$WIDTH/$HEIGHT/$LENGTH/$PREFIX 占位）
#   参考：项目侧 产线/_project_data/h3native_template.json；示例 profile：profiles/example-h3native.json
```



| action              | 干什么                                                                                                                                                                          | 失败语义                                            |
| ------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------- |
| `h3native.generate` | 读项目侧 API 工作流模板（$TOKEN 变量替换）→ POST ComfyUI `/prompt` → 轮询 `/history/{id}` 至完成 → 收产物文件清单。args：`comfyUrl` / `templatePath` / `vars{}` / `timeoutSec`（默认 3600）/ `pollSec`（默认 20） | 模板缺失/HTTP 非 200/执行 error/超时 → FAIL（fail-closed） |

背景与基准（详见项目侧性能调研报告 2026-10-03）：本机 ONNX 分片流式管线 11.1 分钟/秒视频；H3 原生 ComfyUI（int8_convrot + Turbo LoRA + EasyCache + `--lowvram --disable-mmap`）实测 992s/124f@1344×768（10 步）——单段 3×，4 步阶梯 5–6×。  
**坑位备忘**：ComfyUI 启动必须带 `--lowvram --disable-mmap`；SageAttention 在 12GB lowvram 下反慢 2.5–3×（勿开）；EasyCache 为 ComfyUI ≥0.3x 内核自带；API 格式=字典式 `{id:{class_type,inputs}}`；VHS_VideoCombine 出片（SaveVideo 的 format 是 DynamicCombo 需显式值）。

## scaffold 插件：新项目一键接入（62 号《项目目录约定》的通用实现）

```bash
prodline init --projectRoot "<父目录>/<新项目>" --slug <ascii名>
```

一条命令生成：**标准验收目录树**（编剧/分镜/角色卡/角色库/场景库/道具定稿/配音/成片/封面/上传件/阅读件/90-归档-废弃 ＋ 产线运行态）＋ **守护三件套**（项目 `_restart_service.py`、`_project_data/boot.json`、仓库内 `<slug>_boot.py` ASCII 启动器＋项目内字节级副本）。幂等可重跑；slug 必须纯 ASCII（本机 GBK 坑）。之后用户双击生成的 `install_task_<slug>.cmd` 装巡检任务。

## edit 插件：剪辑单文件化（59 号报告 §5-⑤ 落地）

拼接顺序不再硬编码——项目侧一份《剪辑单.json》驱动 `edit.assemble`：

```json
{
  "episode": "EP1",
  "接镜匹配": "无",
  "clips": [ { "shot": 1, "src": "EP001-SC001" }, { "shot": 2 }, ... ],
  "unusedShots": []
}
```


规则（协议借鉴 oh-story-dsh /short-drama-edit 0.1.7）：

- 素材镜头**要么进 clips、要么在 `unusedShots` 交代**，两都不是 → FAIL（"没用上的必须写明"）；
- 镜头重复 / 悬空引用（用了不存在的镜头号）→ FAIL；
- `edit.assemble` = 校验 → **重编码拼接**（`-c copy` 丢时间戳，禁用）→ 与混音轨 mux → 成片；
- 纯校验用 `edit.validateEdl`（可单独挂在 gen 之后当 G4 的一部分）。

## 与现有产线的关系

- **不动**：`v41_drama.py`、ComfyUI、守护（boot.py）全部原样；
- `v41` 插件只是子进程包装（`python v41_drama.py gen|audio|final` + `V41_SB` 环境变量），  
  跑前先探活 ComfyUI（fail-closed）；
- 项目侧已有脚本（build_upload_md 等）不受影响；正文产线门禁照旧。

## 运行语义（verify / resume / lock）

- **可交付判定仅认 PASS**：SKIP（assumed-pass/blocked）一律不算过，进"本次没证明什么"；  
  **唯一豁免**：`optional=true` 的 stage 失败（SKIP 且 why 含 optional=true）——语义即"失败可继续"。
- **曾 FAIL 后重跑 PASS**：`failOverridden` 会把该 stage 降级为**不可交付（待人工确认）**——  
  不允许历史失败被静默洗白。
- **run.lock**：runDir 下的文件锁（tryLock），双开即退出码 3；**OS 级锁**——进程死（含 kill）自动释放，  
  崩溃后无需手工清锁，下次 resume 直接可跑。
- **--resume <runDir>**：从台账重建已完成集合，**仅 status==PASS 才跳过**；  
  ERROR/SKIP/FAIL 一律重跑并打印重跑清单；resume 复用原 runId（台账连续）。

## 已知边界

- `requireTag=true`（音段命名必须带 runTag）在现有 v41 命名下会 FAIL——先保持 false，  
  等按 58 号文档 §5 升级产物命名后打开；
- whisper 比对需要先离线生成转写 txt（ComfyUI-Whisper 节点或 CLI），产线不代跑；
- 字幕烧录/1080×1920 升格仍由现有 v41 后续步骤承担，G3 只做核验。
