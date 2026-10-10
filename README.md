# prodline-java —— 事件驱动的产线工作流引擎

把散落的能力收拢成**可插拔插件 + 标准编排资产 + 事件驱动工作流**。
内核用现成的 [cordis4j](https://github.com/1na-ko/cordis4j)（MIT，JDK21，零第三方依赖）。
项目只做配置，不改引擎；任何项目可直接复用。

## 特性

| 特性 | 说明 |
| --- | --- |
| 能力插件化 | 25 个插件、97 个 action，一个能力一个类，互不影响；`prodline list` 一眼看全 |
| 标准编排资产 | 工作流结构（stage DAG）在 `flows/*.json`，受仓库管控；项目 profile 只声明「用哪条流」＋填路径参数 |
| 事件驱动 | 每个 stage 通过后发 `stage.<id>.done`（失败发 `.failed`），下游写 `waits` 即被唤醒，无硬编码顺序 |
| 门禁体系 | G0–G4 成片门禁＋番茄小说门禁＋质检/擦字/水印等门禁族，全部可单测 |
| 可靠运行语义 | fail-closed／意图先落结果后补／断点续跑／run 级文件锁／交付总闸 verify／四态结论（PASS/FAIL/SKIP/ERROR） |
| 自定义工作流放开 | 三种形态任选（见下），完全自定义只需加 `--allow-adhoc` |
| 新项目一键接入 | `prodline init` 生成标准目录树＋守护三件套 |
| 协议可复用 | 协议面零盘符、零具体项目名（自检 T20 机判，违例即红），换项目/换平台只换配置 |
| 运行治理层 | run.json 运行登记＋`--continue` 自动续跑＋`watch` 进程守护（崩溃自动拉起、红灯转人工）；与服务守护（keeper/infra）分层互补 |

## 操作手册

### 0) 构建与自检（改动后必跑）

```bash
bash build.sh
```

判据：输出的最后一行 `(执行 N/M)` 里 N 必须等于 M，且失败数为 0。
M 写死在 `SelfTest.EXPECTED_CHECKS`；改了断言就按输出提示同步数字。自检零 GPU、零外部网络。

### 1) 看能力 / 看编排 / 体检

```bash
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main list      # 已装配插件与全部 action
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main flows     # 可用标准编排
java -cp "out;lib/cordis4j-core-0.4.2.jar" prodline.Main doctor --profile <p.json>   # 路径与服务体检
```

### 2) 新项目接入（一次性）

```bash
prodline init --projectRoot <父目录>/<新项目> --slug <ascii名> [--repo <守护启动器仓库目录>]
```

生成标准目录树（编剧/分镜/角色卡/场景库/配音/成片…）＋守护三件套。
之后双击项目内生成的 `install_task_<slug>.cmd` 装巡检任务（服务死了自动拉起）。

### 3) 跑工作流

```bash
prodline run --profile <p.json>              # 实跑（会触发真实生产）
```

常用开关：

| 开关 | 作用 |
| --- | --- |
| `--dry-run` | 零副作用演练：验证动作注册与 waits 拓扑并打印计划，不建 runDir 不写台账 |
| `--fromStage <id>` | 从某阶段续跑（之前的阶段记 assumed-pass） |
| `--only <id>[,<id>]` | 只跑指定阶段（其余 SKIP 让路，waits 链不断）；即使已被跳过也会强制真跑 |
| `--skip a,b` | 跳过指定阶段（写错名字直接退出码 2，不静默忽略） |
| `--resume <runDir\|runId>` | 按台账重建已完成集合（只信真实 PASS；FAIL/ERROR/SKIP 一律重跑） |
| `--continue` | 自动发现同配置（profileSha 指纹匹配）的最新未完成 run 并从断点续跑 |
| `--fresh` | 声明确认全新跑（存在未完成 run 时跳过横幅提示） |

profile 推荐写法（只声明流＋数据，不自带结构；示例见 `profiles/`）：

```json
{
  "flow": { "name": "drama-episode", "version": "v1",
            "args": { "g2": { "expectedCount": 12 } } },
  "paths": { "storyboard": "...", "...": "项目路径与参数" },
  "runsDir": "runs"
}
```

### 4) 交付验收

```bash
prodline verify --profile <p.json> --runDir <runsDir>/<runId>   # 交付总闸（全绿=退出码 0）
prodline board  --profile <p.json> --runDir <runsDir>/<runId>   # HTML 看板（结论口径与 verify 一致）
```

要点：

- 只有 **PASS** 算数（SKIP／assumed-pass 不算，进「本次没证明什么」）；
- 曾 FAIL 后重跑 PASS 会降级为**不可交付（待人工确认）**，历史失败不许静默洗白；
- run 级文件锁是 OS 级：进程死了自动释放，崩溃后直接 `--resume`，无需手工清锁；
- resume 复用原 runId（台账连续），verify/board 按 runId 聚合。

## 标准工作流（flows/）

| 流 | 路线 | 必经阶段 | 可选扩展（extendAllow） |
| --- | --- | --- | --- |
| `drama-episode/v1` | EdgeTTS 混音、无字幕 | creative → g0 → gen → g1 → audio → g2 → final → g3 | g4 / archive / archive_audio |
| `drama-episode-voice/v1` | 音色合成＋字幕对齐 | creative → g0 → gen → g1 → voice_synth → voice_mix → g2 → final → subtitle_build → subtitle_burn → g3 | lipsync 三阶段 / g4 / archive / archive_audio |
| `trailer/v1` | 预告片/短片：超分 → 空放大验收 → 装配 → 伪字扫描 | creative → postprocess → srcheck → assemble → textcheck | — |
| `novel-plan/v1` | 大纲阶段（剧本/小说）：**机器自检 → 人工签核**，未签核即卡住 | outline → approval | archive |
| `novel-writing/v1` | **模块一 创意→小说**：创意包→大纲→签核→成稿→字数/污染/钩子门禁→收官产出**章节事件图谱**（模块二交接物） | creative → outline → approval → chapters → pollution → hook → events | uat |
| `novel-adapt/v1` | **模块二 小说→成片**（单集）：事件图谱交接→**分镜事件溯源核验**（每镜 events 必须落图内）→出片→混音→装配→成片门禁 | source → graph → g0 → gen → g1 → audio → g2 → final → g3 | review（reviewer 回路：成片指纹签核）/ g4 / archive / archive_audio |

> **双模块契约**（2026-10-09，借鉴 Toonflow 章节事件图谱）：模块一收官产出 `novel-events.json`（gates.eventGraph 校验结构），模块二开工必验分镜溯源——每镜 `events` 引用必须落在图谱内，「改编自哪段」由机器可查的证据链代替口说；分集地图模式（episodePlan）下每个事件要么分给某集、要么显式 drop，悬空即 FAIL。

- `flows/_deprecated/` 是历史存档：不参与 `prodline flows` 列出与选用。
- 口型三阶段（lipsync_plan/batch/merge）默认不在结构里：要上口型的项目显式补进 stages（带真实 shots），并把 `final.clipsDir` 改指向口型合并产物（转义写法见流内备注）。
- 改了 `flows/` 必须重跑 `bash build.sh`（拷进 out/flows；副本过期引擎会主动告警）。
- 首次 G3 通过后，把台账里的 `assetStamp` 回填 profile 的 `flow.args.g3.expectedAssetStamp`——此后分镜表/定妆照一变动就会被拦。
- 换平台/换视频源：复制一份 profile 换门禁 action 与路径即可，引擎不动。

## 自定义工作流（完全放开）

| 形态 | 怎么配 | 说明 |
| --- | --- | --- |
| ① 引用标准流（推荐） | profile 只写 `flow.name/version` ＋ `flow.args` 参数微调 | 结构由引擎注入，天然合规 |
| ② 标准流＋自带 stages | `flow` 声明与 `workflow.stages` 同时给 | 引擎按 R1–R6 lint，与标准流一致才放行 |
| ③ 完全自定义 | profile 自带 `workflow.stages`，run 时加 `--allow-adhoc` | 不受标准流约束；守门留痕并记入台账限制 |

- 自定义 stage 不用写 Java：`{"action":"exec.run","args":{"cmd":[...],"expectExists":[...]}}`。
- 守门六规则：R1 缺必经阶段 / R2 非白名单阶段 / R3 action 被改写 / R4 依赖被削弱 / R5 顺序漂移 / R6 未注册 action——任一命中即拒跑（flow-drift）。
- profile 未声明 flow 也未自带 stages → 拒跑并列出可用标准流（防「什么都没跑却像成功」）。
- 编排本身也是能力，可被工作流调用：`flow.list / flow.resolve / flow.lint / flow.ready / flow.log`。

### 资产边界（2026-10-09 定，用户规则）

**除 `flows/` 里的标准流程外，项目自设计的工作流一律留在项目侧 `产线/_project_data/`，不允许提交到远程仓库。**

- `flows/` 只放跨项目标准流（novel-writing / novel-plan / novel-adapt / drama-episode(±refs/-full/voice) / trailer / role-portrait）；判定标准 = 换项目即复用、`@paths` 全参数化、零项目专属硬编码。
- 项目侧自定义流（哪怕只是给某一集硬写的逐镜编排）放项目侧 `产线/_project_data/`，随项目走；引擎 ③ 完全自定义形态（`--allow-adhoc`）就是为它们准备的，不进系统仓库。
- 历史污染已清理：`flows/_deprecated/ep1-native.v1.json`（16 个 gen_NN 逐镜硬写、键名内嵌角色名）已于 be14a97 从远程移除；`_deprecated/` 机制保留但只允许放"曾经的标准流"，项目侧流一开始就不该进来。

## 运行治理层（引擎之上）

三层各管一事：**服务守护**（scaffold.keeper 三件套＋infra.*，守护长跑 GPU 服务）→ **运行治理**（本节，把 run 进程当被管对象：登记/发现/续跑/重启）→ **引擎**（WorkflowEngine，只跑一次 run）。

每个 run 在 runDir 落一份 `run.json`（runId / flow / profileSha / status / pid）：

- 进程被杀 → 状态停在 RUNNING → `prodline run --profile <p.json> --continue` 自动发现并从断点续跑（复用台账，PASS 阶段不重出）；
- 门禁红灯（FAILED）→ 修完输入后同样 `--continue` 接着跑；
- `profileSha` 是配置指纹（键序无关）：改了 profile 不自动接旧断点（防新旧输入混跑），确要接手用显式 `--resume <runDir>`；
- 存在未完成 run 时，默认 run 会打横幅提示——`--fresh` 声明确认全新跑。

无人值守守护（陪跑模式，前台坐进 run 到终态）：

```bash
prodline watch --profile <p.json> [--maxRestarts 3] [--intervalSec 30]
```

**全自动托管（独立于 agent 沙箱，关掉会话照跑）**——宿主是 Windows 计划任务（svchost），
不在任何 agent 进程树里：

1. 一次性安装（唯一需要人的动作）：双击 `install-watch-task.cmd`——装 `PRODLINE_Watch` 任务（每 10 分钟）并立即触发；卸载用 `uninstall-watch-task.cmd`；
2. 挂任务/改任务：往 `watch-plan.local.txt` 追加一行 profile **绝对路径**（agent 可直接写；该文件是运行时挂单，git-ignored 不入库，协议仓库保持零盘符/零项目名）→ 哨兵 10 分钟内自取，全程无按钮。首次使用从模板 `watch-plan.txt` 复制一份即可；local 文件不存在 = 空工单，哨兵秒退（安全缺省）；
3. 语义：`watch --ensure --plan` 是**短命哨兵**——扫工单，有「未完成 run 且锁空闲」才拉起 `run --continue` 陪跑，处理完即退出；**没任务秒退，绝不空转常驻**；锁是 OS 级文件锁（进程死自动释放），实例在跑绝不叠加；
4. 红灯（FAILED）哨兵不自动重跑——修输入是人工领域，自动重跑=白烧 GPU；崩溃/断电/被杀 → 10 分钟内自动从断点接上（PASS 阶段不重出）；
5. **GPU 空转守卫**（`--gpuIdleLimit 30`，0=禁用）：红灯 run 超时限后，若本 runsRoot 下**无任何活跃 run** 在等产出、而 ComfyUI 队列还有任务在烧 GPU（如 2026-10-05 v41 红灯后旧口径遗留任务 LoRA 错误循环空烧 2.8h）→ 哨兵自动 `interrupt`＋清 pending。三判据全过才动手：红灯超时×无活跃（锁判不了=保守不动）×队列非空；HTTP 异常一律按不触发下轮再试。守卫先于扫描执行（先清垃圾再拉续跑，避免新任务排在遗留垃圾后多空转一轮）；
6. 自查托管是否生效：哨兵 java 进程的祖先链必须追到 `svchost.exe (Task Scheduler)`；日志在 `watch-task.log`。

以子进程拉起 `run --continue`，按决策表自动处理：完成→收工；门禁红灯→转人工（重启不解决输入问题）；配置/用法错误→放弃；崩溃/锁占用→间隔后自动重启（有额度上限）。设计参照（GitHub 调研，2026-10-04 查证）：conductor-oss（32.2k★，Apache-2.0，持久化编排：状态在盘上、进程可丢弃）、PowerJob（7.8k★，Apache-2.0，DAG 失败节点重跑）、xxl-job（30.6k★，GPL-3.0，心跳/故障转移思想参考、代码不可采）。

## 能力插件一览（25 插件 / 97 action）

| 插件 | action | 用途 |
| --- | --- | --- |
| ledger | （服务） | 台账共享实例：产出方/核验方单一真相源 |
| exec | exec.run | 通用命令执行，工作流接外部命令的官方出口 |
| v41 | gen / audio / final | 现有 Python 产线的子进程包装（只包装不改动，跑前探活 ComfyUI） |
| h3native | generate / generateBatch | ⚡大内存杠杆：H3 原生 ComfyUI 出片（权重全量驻 RAM）——模板变量替换 → 提交 → 轮询收产物（单段/批量） |
| gates | 23 个 | G0–G4 门禁＋创意包/文风/一致性/交付/大纲/审批/**事件图谱**等门禁族 |
| edit | validateEdl / assemble / manifest | 剪辑单校验（没用的镜头必须交代）、重编码拼接＋混音、清单 |
| tomato | wordCount / pollution / chapterHook / dailyQuota / uat / knowledge / tool | 番茄平台小说门禁＋专家知识库＋诊断脚本白名单调用 |
| scaffold | dirs / keeper | 新项目目录树＋守护三件套（`prodline init` 的实现） |
| voice | seed / trim / synth / mix / cast / audit / seedGuard / bgm / ttsModels | 音色种子/参考音修剪/逐句合成/整轨混音等配音族（时间轴单一真相源） |
| subtitle | build / burn | SRT 生成＋烧录（时间轴只认 timeline.json，与音轨同源；台词行带可选 `textEn` → 两行式中英双语块，中文上/英文下，`maxCharsEn` 默认 2×maxChars；翻译由项目侧预置，插件只读不翻） |
| lipsync | plan / shot / batch / merge | 口型重绘（LatentSync）四步 |
| upscale | run / srCheck / flicker / postprocess | ⚡大内存杠杆（tile 旋钮）：空放大检测/闪烁检测/超分/标准后处理串链 |
| qc | run / identity / beast / appearance / lipsync | 成片质检门禁（规格/完整性/空槽/身份/口型/文字） |
| erase | detect / run | 幻觉文字检测与擦除（擦字替代重出整段） |
| watermark | check / remove | 水印自查与去除（自查在前、去除在后） |
| refs | build / probe | 参考图/参考音链路（一致性的源头） |
| drama | gpuMem / motionScan / faceless / textShield / styleState / parallax | 漫剧/动画形态适配（显存守卫、运动量、无脸豁免、文字保护等） |
| bootstrap | probe / plan / verify / collect | 外部依赖的声明式装机与验收（换机可复装） |
| infra | status / ensure / dryRun | 长跑 GPU 生产进程的体检与自愈 |
| queue | run / whenIdle | 串行队列守护：出片 → 后处理 → 质检 → 不合格换种子重出 |
| flowrun | flowrun.run | 按项目侧工作流清单把既有能力命令串成端到端链路 |
| deliver | pack / aiLabel | 交付打包＋AI 生成内容标识（合规硬要求） |
| flow | list / resolve / lint / ready / log | 标准编排的发现/校验/绑定检查（可作工作流阶段） |
| archive | copy | 产物归档 |

## 门禁速查

| 门禁 | action | 拦什么 | 时机 |
| --- | --- | --- | --- |
| 前置 | gates.requires | 创意内容包存在性（缺哪项列哪项） | 工作流第一段 |
| G0 | gates.storyboard | 锚点/visualBasis/角色卡·场景库缺图/**参考图槽位齐备** | gen 之前（不烧卡先拦） |
| G1 | gates.shotDurations | 逐镜实测时长落台账（缺镜文件 FAIL） | gen 后 |
| G4 | gates.referenceGraph | 引用合法性（重复 id/悬空角色/越镜/未声明场景） | gen 后 |
| G2 | gates.audioSegments | 音段数量/新旧/未打标残留 | audio 后 |
| G3 | gates.final | 音画差/分辨率/字幕/素材版本戳/whisper | 交付前 |
| 参考图专项 | gates.pictureRefs | 同上第 ⑤ 判据单跑一次（只吃 storyboard，不要求角色卡/场景库目录与 visualBasis） | gen 之前（refs 出片流专用） |
| 小说 | tomato.* | 字数/污染/钩子/日额度/UAT 复检 | 写作链 |
| 大纲 | gates.outline | 大纲文件缺失/中文字数不足/必备小节（一句话·主线·人物·钩子·分集）缺失 | 大纲成稿后、人工审核前 |
| **人工审核** | gates.approval | 未提交验收单（流程卡住等签核）/ state≠APPROVED / reviewer 为空 / **★验收后对象又被改过（指纹不符）** / 勾选项未打满 | 每次进下游生产前 |

> **两段式卡点（2026-10-08 加）**：机器门禁拦「机器做错的」，人工门禁拦「人没看的」，二者不可互相替代。
> `gates.approval` 的实质是**指纹绑定**：验收单里记着被审文件的 SHA-256，人审完再随手改一版，凭据立刻失效、必须重审——
> 否则就会出现「审的是 A，跑的是 B，台账全绿」这种最贵的假绿。
> 标准流 `novel-plan/v1` 把它们固定成 `outline → approval` 两个必经阶段，下游 stage `waits: stage.approval.done` 即可锁死全链。

G0 输出 `storyboardStamp`（分镜 md5），与 G3 素材版本戳同一思路：gen 吃的分镜必须和验收时一致。

### G0 第 ⑤ 判据：参考图槽位齐备（2026-10-06 加）

**拦什么**：visual 里引用的每个 `<Picture N>`，必须逐张有对应的绑定参考图（`refs_all` 按序对应 Picture 1..N）。缺一张即 FAIL，并点名缺的是第几张；若缺的那个号被写成了「起始帧/开局构图」（`opening composition` / 起始帧 / 首帧），报错里单独标 `(起始帧)`。编号不连续（如 `Picture 1,3`）也 FAIL——对不上位等于绑错图。

**为什么必须拦**：2026-10-06 天师预告片 EP000，12 镜提示词全部引用 `<Picture 2>`（＝起始帧构图），但每镜只绑了 1 张角色定妆照。ComfyUI **照常出片、返回 success**，prodline 全链 PASS ⇒ 一张参考图静默丢失，直到跑完来抽帧验收才发现开局构图无人约束。这是个"命令成功但那件事没发生"的坑，与 H3NativePlugin 的 need-list 同源思路：**有意使用的槽位缺一即 FAIL**，不许塌缩成 WARN（WARN 会被读成"检过、有点小问题"，而真实情况是"根本没绑"）。

**怎么过**（二选一）：① 把缺的那张图补进 `refs_all`（起始帧需先产出冻结关键帧）；② 明确不用该 Picture 时，删掉提示词里对它的引用（不留悬空引用）。`requirePictureRefs: false` 可关，但**不建议**——关了就退回静默丢图。

### 参考图出片流 `drama-episode-refs/v1` 已挂 `g0 = gates.pictureRefs`（2026-10-06 落地）

事故的另一半已补：这条多参考图出片链原先只有 `creative`（素材存在性）＋ `gen`，**storyboard 零门禁**，上述 EP000 事故正是从这条路走出去的。现已加必经阶段 `g0 = gates.pictureRefs`（已进 `required`，`gen` 改等 `stage.g0.done`）。

**为什么不直接挂完整的 `gates.storyboard`**：完整 G0 还要求 `charsDir`/`scenesDir` 路径绑定与逐镜 `visualBasis`，而 refs 流现存项目这两条数据都不成立（实测两个项目共 39 镜均无 visualBasis、profile 未配这两个目录）——硬挂会让老项目在开工第一秒被 `@paths.charsDir 未绑定` 挡死，那是**措施漂移**（把整批作业关在门外）而不是加固。专项门禁只跑第 ⑤ 判据：**新增路径依赖为零**（只吃 `@paths.storyboard`，本流本来就有），判据代码与 G0 同源（`StoryboardGate.pictureErrors` 单一真源，两入口口径不可能分叉），强度不打折。

后果须知（刻意设计）：自带 stages 走形态②的项目若不含 `g0`，会被 R1「缺必经阶段 g0」拒绝开工；唯一允许的降级是项目 profile 里显式落笔 `flow.args.g0.requirePictureRefs=false`（留痕），不能默默拆掉。

> 门禁覆盖现状：`drama-episode/v1`、`drama-episode-voice/v1` 走完整 G0；`drama-episode-refs/v1` 走第 ⑤ 判据专项门禁；`role-portrait/v1`、`trailer/v1` 无 storyboard 门禁（前者出的是参考图本身、后者只做后期装配，均不出画面，判据不适用）。

## 扩展规则（加新能力怎么走）

1. **新能力 = 新插件**：一个能力一个 `Capability` 类，注册进 `Main.capabilities()`（唯一清单），`prodline list` 必须可见。
2. **要固化编排 → 加标准流**：`flows/<name>.v<n>.json`（`_schema: prodline-java/flow-template/v1`），改结构走仓库改动＋自检。
3. **禁止在本协议仓库下写临时脚本**：项目特定逻辑放项目侧（profile 数据 / exec.run / 项目侧工作流清单）；通用逻辑做成插件进协议，其他项目直接复用。
4. **协议内不写死具体项目**：协议面（src/ ＋ profiles/ ＋ flows/ ＋ 根目录 *.md）零盘符、零具体项目名——自检 T20 机判。
5. **改完必跑 `bash build.sh`**：编译＋资产拷贝＋自检，全绿才算完成。

## ⚡ 大内存杠杆（64G 内存怎么用满）

| 杠杆 | 在哪 | 用法 |
| --- | --- | --- |
| H3 模型全量驻留内存 | **h3native** | ComfyUI 启动参数 **`--disable-mmap`**（权重不走 mmap 惰性加载，**全量进 RAM**）＋**`--disable-fast-disk`**＋**`--high-ram`**。三者必须同时给，缺 `--disable-fast-disk` 则杠杆失效（见下方实测）。ComfyUI 自带的模型缓存保持默认开，**勿加** `--cache-none` |
| 超分 tile 旋钮（内存峰值换速度） | **upscale.postprocess**（trailer 流） | tile 越大内存峰值越高、越快。项目侧 `flow.args` 覆盖，不动标准流默认值：`"flow": { "name": "trailer", "args": { "postprocess": { "tile": "768" } } }`；出厂默认 384（保守值），64G 内存建议 512–768 |
| 多服务同时常驻 | **queue / infra** | 64G 内存足够 ComfyUI＋配音＋口型等服务同时常驻（免交叉重载）：`infra.status` 体检、`queue.run` 串行排产让 GPU 不留空档 |

### 为什么是这三个参数（源码实证，勿凭记忆增减）

| 参数 | 默认 | 为什么必须显式给 | 源码依据 |
| --- | --- | --- | --- |
| `--disable-mmap` | **关**（即默认在走 mmap 惰性映射） | 不给则 safetensors 按 mmap 按需换页，权重不全量进 RAM | `comfy/cli_args.py:208` + `comfy/utils.py:42,174` |
| `--disable-fast-disk` | **自动判定**（本机 NVMe 判为 True） | ⚠ **最容易漏的一项**：不显式关，ComfyUI 会把不是 altreator 快的盘当成"可以直接卸载的落点"，`ops.py` 因此**跳过 `pin_memory` 分支** → 权重走 disk-backed offload，64G 内存等于没用上 | `comfy/storage.py:104-111`（自动探测） + `comfy/ops.py:232` |
| `--high-ram` | 关 | 让 `ops.py` 走 `pin_memory` 分支、允许用更多 RAM／页文件 | `comfy/cli_args.py:144` + `comfy/ops.py:232` |
| `--lowvram` | 关 | **加了没用，不要加**：dynamic vram 默认已启用，此时该参数被显式忽略 | `comfy/cli_args.py:170` help 原文 + `:318 enables_dynamic_vram()` |
| `--cache-none` | 关 | **勿加**：关掉模型缓存后每次重出都会重新加载权重 | 本表首行 |

**实测（2026-10-06，天师预告片 EP000 / RTX 3060 12G + 64G DDR4）**：只加 `--disable-mmap` 时，`Model storage policy` 仍打出 `fast_disk=True`、ComfyUI 进程驻留仅 **28.5 GB**；补上 `--disable-fast-disk --high-ram` 后，`fast_disk=**False**`、驻留升至 **42.9 GB**（+14.4 GB，H3 全链权重基本全部常驻）。该次 768×1344/124 帧单镜约 17 分钟。

参考启动式（仍须 ffmpeg8-shared 在 PATH，否则 torchcodec 找不到 DLL）：

```
cd <ComfyUI 安装目录>
set PATH=<ffmpeg8-shared 解压目录>\bin;%PATH%
set KMP_DUPLICATE_LIB_OK=TRUE
python main.py --windows-standalone-build --disable-metadata --disable-mmap --disable-fast-disk --high-ram
```

> ⚠ 改的是**共用常驻服务**的启动参数：动之前确认 GPU 上没有别的项目在跑出片，改完用 `prodline doctor --profile <p>` 复核 `comfyui OK HTTP 200`。

## 已知边界

- `gates.audioSegments` 的 `requireTag=true` 在现有 v41 命名下会 FAIL——先保持 false，产物命名升级后再打开。
- whisper 台词比对需先离线生成转写 txt，产线不代跑。
- 字幕能力已内置，且在 `drama-episode-voice/v1` 里是必经阶段（拼完 → SRT → 烧录 → G3）。中英双语走两行式（timeline 台词行加可选 `textEn`，项目侧预翻译、产线只读不翻），业界行序惯例：原文第一行/译文第二行。
- watch 陪跑/哨兵已过自检与冒烟，尚未在真实 GPU 生产 run 上完整演练过一轮。

## 合规与用途声明

- **第三方组件**：内核 `cordis4j-core`（`lib/` 内二进制分发）为 MIT 许可，版权与许可声明见 `THIRD-PARTY-NOTICE.md`；调度类开源项目（xxl-job 等 GPL 实现）仅借鉴设计思想，无源码级复制。
- **双重用途能力边界**：`erase`（文字擦除）与 `wm`（水印去除）仅限处理**自有或已获授权**的素材——不得用于去除第三方作品的水印或署名；生成内容（漫剧/短剧等）须符合平台内容合规要求。
- **托管脚本边界**：`install-watch-task.cmd` / `watch-sentinel.bat` 仅为**本机产线自用**设计（注册当前用户计划任务、不提权、不改注册表、不开网络端口）；复制到其他环境使用前应自行审查。

## 历史与特性日志

- 新特性/修复日志：`CHANGELOG.md`
- 旧协议（Python）→ 本协议能力搬迁对照：`能力搬迁对照.md`
