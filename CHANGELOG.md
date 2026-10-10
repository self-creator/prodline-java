# CHANGELOG —— prodline-java 新特性/修复日志

> 本文件承接特性与修复的历史记录（README 只保留特性与操作手册）。
> 协议面文件，同样受自检 T20 洁净约束（零盘符、零具体项目名）。

## 2026-10-10

- **超分双 provider 固化进标准流 + ncnn 臂提速（实跑事故修复，天师 EP01 交付实测触发）**：① `upscale.py` 的 `_run_ncnn` 由**逐帧调 exe**（每次调用含进程启动开销，实测 ~4.9s/帧）改为**目录批量**（实测 ~3.0s/帧，576×1024→×4 Vulkan），输出文件名保持 `f_*.png` 一致、下游帧数校验不变，失败 fail-closed；② 标准流（`drama-episode-refs-full/v1`、`novel-adapt/v1`）upscale 阶段 env 通道补齐 `UPSCALE_BIN/UPSCALE_MODEL=@paths.*`（引擎 per-stage env 本就为此设计，此前只通了 PROVIDER 一键），`timeoutSec` 7200→10800——comfy 路整片超分实测 198 分钟（96 帧分块×9 分钟），7200s 上限必撞线（实跑在第 12/22 段被兜底杀掉，退出码 -999）；③ 两条运维坑写进流内 `_note` 与本日志：**运行时读 `out/flows/`（build.sh 从 `flows/` 拷贝），改流程 JSON 必须同步 cp，否则改动静默不生效**；**ncnn `-n` 模型名必须与本机包内 models/ 下的实际文件名完全一致**（`RealESRGAN_x4plus` 会被拼成不存在的 `RealESRGAN_x4plus.param` 直接 `_wfopen failed`，本机包实名是小写连字符 `realesrgan-x4plus`）。profile 侧选型只改 `paths.upscaleProvider`（comfy|ncnn）+ 两个机器路径，不改代码。

## 2026-10-09

- **双模块化标准流 + 事件图谱门禁（借鉴开源短剧工作台 Toonflow 的可取设计，GitHub 调研对比报告 2026-10-09）**：把创作链拆成两个有机器契约的模块——① 新标准流 `novel-writing/v1`（创意→小说）：创意包→大纲自检→人工签核→成稿→字数/污染/钩子三道门禁→**收官强制产出章节事件图谱**（`novel-events.json`，结构机判：events 非空/id 唯一/chapter 正整数）；② 新标准流 `novel-adapt.v1`（小说→成片，单集）：开工必验**模块间交接物**——`gates.eventGraph`（新 action）核验分镜溯源：每镜 `events` 引用必须落在图谱内、缺声明或引到不存在 id 都 FAIL（「改编自哪段」从口说变成机器可查证据链）；可选 `episodePlan` 分集地图模式：每个事件要么分给某集、要么显式 drop，悬空即 FAIL（与剪辑单「没用的必须交代」同哲学），同事件分两集（重复改编）也 FAIL。③ `gates.approval` 复用为 **reviewer 回路**（novel-adapt 可选 `review` 阶段）：成片 SHA-256 指纹签核，regen 后凭据自动失效——「AI 产出未经人验收不得外发」的机判落点。④ `gates.referenceGraph` 输出补 **relations 边表**（shot→char 台词边 / clip→shot）入台账：镜头↔角色↔剪辑单关系从「校验过就扔」变成机器可查图数据（关系级查询/断链检测的地基）。⑤ 校正 README 能力计数为机判口径（T44 实测 25 插件/97 action，原文 24/92 已过期）。自检 135→147 全绿（T48 十二断言：图谱结构×4/分镜溯源×3/分集地图×3/双流在册×2；两条新流同时被 T44 全流 lint 自动覆盖）。刻意不做：无限画布 GUI、供应商可编程沙盒——创作交互归 agent 会话，引擎只管机器契约。（本次）

## 2026-10-08

- **新增两段式卡点：`gates.outline`（大纲机器自检）＋ `gates.approval`（人工审核门禁）＋标准流 `novel-plan/v1`**。起因是当日实况：某新项目开工时**正文先于大纲产出**——不是没人知道"要先定大纲"，而是**"大纲合格"此前没有任何机器判据**，全靠人读；人一忙，"跳过大纲"就成了默认路径，而大纲是全书唯一「改一次省十万字」的地方，它没锁死之前下游产出全是白费。修法不是加一句口头纪律，而是把卡点做成能力。
  - **`gates.outline`**：三判据全过才 PASS —— ①大纲文件存在 ②中文字数 ≥ `minChars`（默认 800）③`requiredSections`（默认一句话/主线/人物/钩子/分集）逐项在正文中出现，缺哪项点名哪项。空/缺配置一律 FAIL（沿用本项目"没配置不得读成检查通过"的既有纪律）。
  - **`gates.approval`**：五判据全过才 PASS —— ①验收单存在（**不存在 → 流程就停在这里等人工签核**，不自动放行）②`state` 在白名单内（默认 APPROVED）③`reviewer` 非空 ④**验收单记录的 `subjectSha256` == 被审对象当前 SHA-256** ⑤`requireItems` 逐项为 `true`（"没勾"不得读成"通过"）。
  - **为什么④是这套机制的核心**：没有指纹绑定，人审完随手改一版，凭据照样是绿的 —— 就会出现「审的是 A、跑的是 B、台账全绿」。有了它，**改一个字就得重审**（实测：改动被审文件后同一条命令由 PASS 转 FAIL 并点名"原验收作废"）。
  - **标准流 `novel-plan/v1`**：`outline → approval`（`required` 双必经），下游 stage 只要 `waits: stage.approval.done` 即被锁死；`extendAllow: archive`。语义分工写进 README：机器门禁拦「机器做错的」，人工门禁拦「人没看的」，二者不可互相替代。
  - **能力边界实测（已写进流内 `_note`，避免下次再踩）**：引擎的 `@paths` 深替换**只对字符串生效**（`WorkflowEngine.substString`）。把 profile.paths 里的**数组/数字**经 `@paths.xxx` 引用进 stage args，会先被字符串化（数组 → `"[a, b]"`），插件侧 `Json.arrOr` 随即抛 `字段不是数组` ⇒ stage **ERROR**（本轮实测：首跑即红，台账堆栈直达 `GatesPlugin.outline`）。故 `novel-plan/v1` 中 `minChars`（数字）与 `requiredSections` / `requireItems`（数组）一律写成**字面量**，项目侧要改走 `flow.args.<stageId>` 覆盖；同时两个新门禁**已兼容分隔字符串写法**（`,` `，` `、` `;` `|`），供确实需要外部引用的项目使用。
  - **两段式卡点的实测证据（不靠文档自证）**：①未签核 → `outline PASS / approval FAIL`，理由是「未提交人工验收单——流程卡在此处等人工签核」；②**负向自测**：把验收单改成 `state=APPROVED` + `reviewer` 有值 + 7 项 checklist 全 `true`，但 `subjectSha256` 故意写错 → 仍 **FAIL**，理由「★ 被审对象在验收后被修改（指纹不符）——原验收作废」。即「审的是 A、跑的是 B」这条最贵的假绿被直接堵死。自测后验收单已复原为 `PENDING`（**agent 不代签**）。
  - 自检：`bash build.sh` → **136 通过 / 0 失败（执行 135/135）**，条数闸门未变（本轮为 action 注册与流资产新增，未改断言）。

## 2026-10-06

- **`drama-episode-refs/v1`（带参考图出片标准链）挂上必经门禁 `g0 = gates.pictureRefs` —— 事故左移，补上"参考图静默丢失"的另一半成因**：2026-10-06 某 12 镜竖屏预告片，提示词全部引用 `<Picture 2>`（＝起始帧/开局构图），每镜却只绑了 1 张角色定妆照 ⇒ 起始帧从未进入 ref_images，ComfyUI **照常返回 success**、产物照常落盘、全链照常 PASS。当日已在 G0（`gates.storyboard`）加第 ⑤ 判据并扩自检 134→135 条；但本轮追查发现**该流压根没调 G0**——它当时只有 `creative`（素材存在性）＋ `gen`，storyboard 零门禁，事故正是从这条路走出去的。故新增动作 `gates.pictureRefs`（`StoryboardGate.checkPictureRefs`）＝把第 ⑤ 判据单独可调用，并在标准流里加必经阶段 `g0`（进 `required`，`gen` 的 waits 由 `stage.creative.done` 改为 `stage.g0.done`）。**选型为什么不是直接挂完整 `gates.storyboard`**：完整 G0 还要求 `charsDir`/`scenesDir` 的路径绑定与逐镜 `visualBasis`（协议 v2），而用 refs 流的现存项目这两条数据都不成立（实点：2 条 profile 共 39 镜**全无 visualBasis**、两条 profile 均未配这两个目录）——硬挂会让它们开工第一秒被 `@paths.charsDir 未绑定` 与「缺 visualBasis」挡死，那是**措施漂移**（把作业关在门外）不是加固。专项门禁**新增路径依赖为零**（只吃 `@paths.storyboard`，本流 creative/gen 已强制绑定它），判据代码与 G0 同源（共用私有 `pictureErrors` 单一真源，两个入口不可能分叉成两种口径——而参考图丢失恰恰是"不报错"的那类故障，口径分叉即防线失效）。三态语义与 G0 一致（用了 `<Picture N>` 才判；未用记 N/A，不假装核过）。刻意：允许跳过的唯一方式是项目 profile 里显式落笔 `flow.args.g0.requirePictureRefs=false` 留痕，不许默默拆掉）。
- **上面这条改动的双项目实证（不靠 README 自证）**：同一版 Czech11 对两条真实 profile 各跑一次 `--only g0`（只读 JSON，零 GPU 副作用）——事故项目 **12 镜全部 FAIL 且逐镜点名缺哪一张**（4 镜标 `(起始帧)`、另有 2 镜缺 Picture 3、2 镜缺 Picture 4，比人工抽帧时"只看到起始帧"更全）；另一条 27 镜 profile **PASS**（未用 `<Picture N>` 语法 → 判据不适用，不得误伤）。对照组：标准守门输出 `[GUARD] ACCEPT mode=standard-flow flow=drama-episode-refs/v1 stages=3`。自检扩至 **135 条，136 通过 0 失败**。

## 2026-10-05

- **GPU 空转守卫 `gpuIdleGuard`（RunRegistry）＋哨兵 `--gpuIdleLimit 30`（0=禁用）**：起因是红灯 run 结束后，旧口径遗留任务仍在 ComfyUI 里 LoRA 错误循环空烧 GPU 2.8h 零产出——「红灯转人工」≠ 允许 GPU 无主空转。三判据**全过才动手**（防误伤多项目共用 ComfyUI）：①红灯超时限（FAILED run 的 endedAt 距今 > limit，时间戳坏=不算证据宁不动手）；②本 runsRoot 下无活跃 run（RUNNING+锁被持=活跃不动；RUNNING+锁空闲=死残留放行；锁判不了=保守当活跃绝不动 GPU）；③ComfyUI /queue running+pending>0。动作=POST /interrupt＋POST /queue clear；HTTP 异常一律按「不触发，下轮再试」。ensure 分支里**守卫先于 profiles 扫描**（先清遗留垃圾再拉续跑，否则续跑新任务排在垃圾后多空转一轮）。
- **watch 哨兵拉起的 run 输出落盘（修排查盲区）**：`watchOne` 增第 4 参 `logToFile`——ensure 拉起时子进程 stdout/stderr 合流追加写 `runsDir/_watch_<profile名>_<时间戳>.log`（此前 inheritIO 吞进哨兵控制台，计划任务宿主下无人可见，红灯现场彻底丢失）；前台陪跑传 false 行为不变；落盘初始化失败自动回退 inheritIO 不影响守护。
- **T46 GPU 空转守卫自检（8 断言，mock ComfyUI 用 JDK 自带 HttpServer）**：无 FAILED→待命／坏时间戳不算证据／未超时限不动／超时但队列空不动／活跃 run 锁判不了保守不动／超时+死残留+队列非空→动手且收到 interrupt+clear／无 comfyUrl 不报错。自检 120→**128 全绿**。

- **新增标准流 `drama-episode-refs/v1`（带参考图的 H3 原生出片链）——补上「参考图剧无法用标准流」的缺口，并让 watch 哨兵续跑重新可用**：根因实证——`drama-episode/v1` 的 gen 是 `v41.gen`，而 `V41PipelinePlugin.java:30-33` 只把 `start` 与分镜表（`V41_SB` 环境变量）交给老 Python 产线，**没有任何参考图通道**；凡需把定妆/道具/场景参考图递给 `MiniMaxH3ReferenceToVideo`（1ref 主图 / 2ref / 3ref）的剧只能自带 `workflow.stages` 走 `--allow-adhoc`，而哨兵续跑子进程 `RunRegistry.childRunCommand()` 固定拼 `run --profile X --continue`（不带 `--allow-adhoc`）⇒ 被编排守门 REJECT（实测退出码 2）⇒ **崩溃后自动续传断链**。本流把 gen 换成 `h3native.generateBatch`（支持 refMap/propRefMap/propRefMap2），项目即可用形态①声明 `flow` 告别 adhoc：实测同一 profile **不带 `--allow-adhoc`** 时 `[GUARD] ACCEPT mode=standard-flow`，`--continue` 续跑命令同样放行。设计要点：① `comfyUrl/templatePath/storyboard` 走 `@paths` 必填，其余给了通用缺省（竖屏 768×1344）；② **刻意不写死 2ref/3ref 模板路径**（`propTemplatePath/propTemplatePath3` 缺省空串）——否则单参考图项目会因缺 `@paths` 键在开工第一秒报「未绑定」；refMap 等大映射由项目经 `flow.args.gen.*` 覆盖（`StandardFlows.inject` 用 `args.putAll(patch)` 合并）。踩坑留痕：`inject()` 会把 `stages` 数组里**每一条**都注入（不只是 `required`），首版把可选门禁 g1 写进 stages 导致路径不齐的项目直接崩（`@paths.shotsDir 未绑定`）⇒ 可选阶段不得预先写进 stages，见流内 `_extendNote`。当前只保留 `creative+gen`（与迁移前项目自带自定义编排行为等价，不新增门禁以免中途假红）。自检 121 通过 0 失败不变。（本次）

- **上条 commit 的三家交叉复检（补做——该 commit 先推送、后补复检；今后产线仓库一律前置复检再推）**：payload `_cc_flow_refs.json`，结果 **2:1 通过**（混元通过 / 智谱GLM 通过 / DeepSeek 不通过），综合裁决以多数派放行。少数派与中危项逐条处置：
  - ① 高｜「措辞易被读成绕过守门」→ **已改**：`_note` 澄清形态③**不是绕过守门**（fail-closed 仅指「自带 stages 却未声明 flow、且未加 `--allow-adhoc`」这一情形，守门照旧执行），`--allow-adhoc` 只是逐次申请手续、且无人值守续跑带不上它；本流是把自定义编排**固化为受仓库管控的标准流**，校验强度不降反升。同时补 `flow.args.<stageId>` 覆盖语义（`inject` 用 `args.putAll(patch)`）与素材内容合规归口（项目侧自制素材＋既有 qc/erase/wm/drama.textShield 承接）。
  - ② 高｜「`h3native.generateBatch` 参数名缺实证」→ 已给源码证据（`H3NativePlugin.java` 参数清单）＋本轮 27 镜实跑在用（镜 07/08 已出片）。
  - ③ 中｜「空串/空对象缺省语义未证」「`waits` 事件链未证」→ **待验证**，等 GPU 空闲后补：最小冒烟（仅必填 4 键＋1 镜，验证 `propTemplatePath/refMap` 全缺省不崩）＋断点续跑演练（kill 后 `--continue` 真接上）。
  - ④ 治理项（**待裁决，不阻断当前使用**）：gate-free 流是否由引擎打 WARN/度量（如 gateCoverage）；`extendAllow` 通用扩展前缀机制（如 `user.*`）；`generateBatch` 对 ref 类参数全空打 WARN；`inject` 全量注入是否加显式校验提示。**四项均已写进流内 `_extendNote`**（逐项标注为待裁决）。
- **第二轮复检（措辞/治理说明修订）1:2 不通过 → 修订后重跑**：payload `_cc_flow_refs_wording.json`，混元通过、DeepSeek 与 GLM 不通过（退出码 2）。逐条修复：① 合规归口措辞被读成"合规自证"→ 改为「**卡点由项目侧强制链承载**，本流既不承载也不替代任何合规卡点」，并补「本流不新增外部调用、素材去向由项目侧部署形态决定」；②「校验强度不降反升」与 `_extendNote` 的「不含 G0/G1/G4 门禁」表面矛盾 → 加**结构层面**限定并交叉引用治理项①；③「未声明 flow 即 fail-closed」被泛化 → 点明该 fail-closed 仅指"自带 stages 且未加 `--allow-adhoc`"这一情形；④ **本轮修订自身引入的交叉引用失实**（CHANGELOG 称四项治理项已写进 `_extendNote`，实际只写了两项）→ `_extendNote` 补全 ③④。教训：改文档同样会引入新的失实，"纯文档修订"不能豁免复检。（本次）

- **第三轮复检（第二轮修订后重跑）：三家一致通过、退出码 0**：payload `_cc_flow_refs_r3.json`。确认四项修复均已落地且未引入新失实——合规归口改「卡点由项目侧强制链承载」＋补「本流不新增外部调用」；「校验强度不降反升」加**结构层面**限定并交叉引用治理项①；fail-closed 限定到「自带 stages 却未声明 flow、且未加 `--allow-adhoc`」这一情形；`_extendNote` 补全治理项 ③④。
- **第四轮复检（低危措辞修订）：三家一致通过、退出码 0**：payload `_cc_flow_refs_r4.json`。三处修订——(a) `_note` 出境表述改条件式并补「日后接入非境内端点须同步修订本句」；(b) 治理项③补「是否要求」二字；(c) CHANGELOG 第二轮段落②引用的原文对齐 `_extendNote` 实际用词「不含 G0/G1/G4 门禁」。GLM 另留一条低危（自述不阻断推送、可随下次文档修订处理）：原句「仅本机部署方可不出境」把不出境的必要条件落在**部署拓扑**上，而是否出境取决于数据**实际送达端点的属地**——境内非本机部署同样不出境。
- **本轮（第五轮）修订：采纳上条低危措辞后重新复检**：出境句改为「素材与产物是否出境取决于其实际送达端点的属地，境内端点即不出境（本机部署为其中一例）」；同时把第二轮段落①引用的「未声明 flow 即 fail-closed 拒跑」统一对齐为限定情形（与流内 `_note` 同口径）。payload `_cc_flow_refs_r5.json`。（本次）

## 2026-10-04

- **watch 工单模板与运行时挂单分离**：哨兵改读 `watch-plan.local.txt`（运行时挂单，git-ignored），`watch-plan.txt` 回归纯模板——挂单里的盘符/项目名（运行时数据）不再可能混入协议仓库（违反零盘符/零项目名洁净精神的隐患，趁计划任务未安装时拍板改掉）。local 文件不存在 = 空工单哨兵秒退 rc0（安全缺省）；模板头注明复制即用。多项目接入口径：工单每行一个 profile 绝对路径，哨兵按各 profile 自己的 runsDir 扫描、profileSha 匹配，互不干扰。冒烟：local 不存在/纯注释两场景 rc0 秒退。自检 121 通过 0 失败不变。（本次）

- **subtitle 中英双语字幕（两行式）**：timeline/lines 台词行新增可选 `textEn` → SRT 同一条目输出两行式双语块（**中文第一行、英文第二行**，业界行序惯例），一次烧录无二次画质损失；无 `textEn` 与旧行为完全一致（向后兼容）。英文行宽 `maxCharsEn` 默认 `2×maxChars`（同字号下英文占宽约为中文两倍），可显式覆盖；折行复用现有 `wrap`（按标点断＋硬切）。翻译文本由项目侧预置（timeline 预翻译），**插件只读不翻**（配置外置原则）。方案经 GitHub/Netflix 双语字幕实践调研定稿（两行式 SRT 单滤镜 vs ASS 双样式 vs MKV 软字幕多轨）。自检 T28 +2 断言（双语块结构/中上英下/英文折行/无 textEn 单语、maxCharsEn 显式覆盖），总数扩至 120，实测 121 通过 0 失败。（本次）

- **推送前三家交叉复检（2:1 通过）落地意见**：全库机检补扫（密钥形态/用户路径/UNC/邮箱——洁净哨兵不覆盖脚本与模板的缺口补上，全净）；新增 `THIRD-PARTY-NOTICE.md`（cordis4j-core MIT 声明随库保留）；README 新增「合规与用途声明」节（双重用途能力边界：擦字/水印仅限自有授权素材；托管脚本仅本机产线自用；GPL 项目仅借鉴思想）＋已知边界补「watch 尚未真实 GPU 演练」。少数派（DeepSeek）提出的计划任务双用途风险已由托管脚本边界声明承接。（本次）
- **watch 全自动托管（独立于沙箱）**：哨兵模式 `watch --ensure --plan <工单>`——短命进程，扫工单里每个 profile 的未完成 run：有且锁空闲才拉起 `run --continue` 陪跑，处理完即退出；**没任务秒退（自动销毁），绝不空转常驻**。防叠加判据用 run.lock 的 OS 级 FileLock（进程死 OS 自动释放）＋`probeLockFree` 探活；`ensureGate` 决策表：无任务=0 / 锁被持或判不了=1（保守防叠加，两方向错代价不对称时偏向不拉起）/ 红灯 FAILED=3（**哨兵不自动重烧 GPU**——修输入是人工领域，与 watchDecision rc=1 同哲学）/ 锁空闲 RUNNING=2 拉起续跑。工单读取 `readPlanFile` 支持多行（# 注释、空行跳过）＋编码自适应（UTF-8 严格解码优先，非法序列回退 GBK——兼容 cmd echo 落盘）＋BOM 剥离。配套资产：`install-watch-task.cmd`（一次性装 Task Scheduler 任务 PRODLINE_Watch，每 10 分钟，宿主 svchost 不在 agent 进程树，关会话照跑）、`uninstall-watch-task.cmd`、`watch-sentinel.bat`（ASCII 启动器，输出落 watch-task.log）、`watch-plan.txt`（工单模板）。日常挂单=往工单追加 profile 绝对路径，哨兵 10 分钟内自取，**全程无人工按钮**；唯一一次人工动作是安装（沙箱内 schtasks 被本机安全策略拉黑，属硬边界）。崩溃/断电/会话被杀 → 10 分钟内自动从断点接上。自检 T45 扩至 118 项（+10：工单读取×4 / 锁探活×3 / 门控×3），实测 119 通过 0 失败；哨兵三场景冒烟全过（注释工单秒退 rc0 / 坏工单报错跳过 rc0 / 真实 profile 无未完成 run 跳过 rc0）。（本次）
- **README 新增「⚡ 大内存杠杆」节**：标注 64G 内存的三处用满点——h3native（ComfyUI `--disable-mmap` 权重全量驻 RAM ＋ `--lowvram` 按层进显存）、upscale.postprocess 的 `tile` 旋钮（flow.args 覆盖，内存峰值换速度，出厂默认 384 不动）、queue/infra 多服务常驻。（本次）
- **运行治理层（引擎之上）落地**：新增 `RunRegistry`——run.json 运行登记（runId/flow/profileSha/status/pid）、可续跑扫描（RUNNING/FAILED=可续，DONE=不可续，无登记只提示不自动接）、profileSha 配置指纹（`Json.canonical` 键序无关规范序列化 + SHA-256，改了配置不自动续旧断点）、watch 重启决策表（rc0 收工 / rc1 红灯转人工 / rc2·rc4 配置错误 / 崩溃·锁占用有额度重启）。CLI 已接线：`run --continue/--fresh` + run.json 登记/收尾 + `watch` 命令（子进程拉起 `run --continue`，决策表驱动重启）。自检新增 T45 共 11 项（总数 108）。分层共识：服务守护（keeper/infra）守护长跑 GPU 服务，运行治理层守护 run 进程，引擎只跑一次 run。架构评审由「TimeYes·AI 架构师」专家参与定稿；设计参照 conductor-oss（32.2k★）/ PowerJob（7.8k★）/ xxl-job（30.6k★，GPL 仅思想）。
- **README 重构**：改为「特性＋操作手册」最简结构，历史叙事移入本文件。（本次）
- **全量搬迁收官**：旧协议 18 插件/30 命令全部迁入 Java 引擎，action 达 91 个；自检扩至 97 条，新增 T41 搬迁覆盖总闸（旧协议命令必须全部已注册，防漏注册）。对照明细见 `能力搬迁对照.md`。
- **新插件入库**：qc（成片质检 L1–L5）、erase（幻觉文字检测/擦除）、watermark（水印自查/去除）、refs（参考图/参考音）、drama（漫剧适配六项：显存守卫/运动量/无脸豁免/文字保护/画风态/视差层）、bootstrap（装机四动词）、infra（托管运维三动词）、queue（串行队列守护）、flowrun（全流程编排）、deliver（交付打包＋AI 标识）；upscale 自旧协议搬迁（空放大/闪烁/超分/后处理）。
- **h3native 扩展**：`h3native.generateBatch` 批量出片动作接入，可挂 drama-episode-voice 流。
- **标准流修复**：drama-episode 的 audio 死链（原等一个从没人发的事件，改等 `stage.g1.done`）；g2 口径统一（expectedCount=0 只查存在与新鲜度，精确对账走 flow.args 覆盖）；drama-episode-voice 的口型三阶段移出默认结构、进 extendAllow 白名单（消除「出厂默认必违反能力契约、静默降级出无口型成片」的结构缺陷）。
- **flows/_deprecated/ 落地**：历史流（ep1-native 等）移入存档子目录，不再被 `prodline flows` 列出或选用（目录只扫一层是机制保证）。
- **仓库清洁**：移除根目录调试残留（复检 payload、cross-check 日志）与临时脚本目录（tmpdbg/tmpdbg3，含误入库的调试 Java 与测试图）；`.gitignore` 收紧为 `tmpdbg*/`＋`_cc_*.log`。配套规则：本协议仓库内禁止落临时脚本，临时产物一律不入库。
- **推翻历史结论**：「本机 JDK 正则引擎不可信」实为旧哨兵用 `matches()` 写错所致；T12 现按 `find()`/`matches()` 双语义实测绿。「产线代码零正则」纪律保留（手工解析更可控，不是为绕 JDK）。

## 2026-10-03（仓库首日，V1–V4 复检轮）

- **引擎诞生**：cordis4j 内核＋事件驱动工作流＋能力插件（ledger/exec/v41/gates/archive）＋G1–G3 门禁＋台账证据链＋11 项自检全绿。
- **标准编排资产化**：flows/ 升为系统资产＋守门 lint（R1–R6）＋`--allow-adhoc` 显式放行＋未声明 flow 拒跑（fail-closed）；`flow.list/resolve/lint` 成能力。
- **gates.requires**：创意内容包存在性检查（取优自 prodline-capability flow-run 契约）；`run --only` 单阶段、`--dry-run` 零副作用演练。
- **h3native 插件**：H3 原生 ComfyUI 线接入（模板变量替换 → /prompt 提交 → /history 轮询收产物；基准实测 992s/124f）。坑位备忘：ComfyUI 启动须带 `--lowvram --disable-mmap`；SageAttention 在 12GB lowvram 下反慢 2.5–3 倍（勿开）；EasyCache 为内核自带；API 格式=字典式；出片用 VHS_VideoCombine（SaveVideo 的 format 是 DynamicCombo 需显式值）。
- **resume/verify 语义收口**：resume 双形态（runDir/runId 自动拼）；只有真实 PASS 算完成（assumed-pass 不毒化）；verify/board 与 run 共用 profile 注入逻辑（修「能跑不能验」）；failOverridden 降级不可交付；optional 豁免判据统一；run.lock OS 级。
- **tomato 插件**：叙述者口呼禁名 spokenForbidden；tomato.uat UAT 必检门禁（报告在位＋不过期＋放行结论）；tomato.knowledge/tool 专家知识库 vendored（52 references＋22 诊断脚本）＋白名单工具调用。
- **协议洁净 T20**：协议面零盘符、零具体项目名机判哨兵，扫描面扩至 src/＋profiles/＋flows/＋根目录 *.md。
- **多轮复检修复**：退出码语义（未知子命令=2、list 装配失败=2、board 结论与退出码同判据）、flag 重复/缺值报错、占位符三处统一（收集器/替换器/转义同构）、JSON 加固、G0 边界匹配、批量产出假绿修复等。

## 2026-10-02（前置调研）

- 番茄平台小说判据调研定案：字数=含符口径（单章 [1000,50000]、标准 ≥2200）、污染黑名单、章末钩子、日额度——后续内化为 tomato 插件的机判门禁。
