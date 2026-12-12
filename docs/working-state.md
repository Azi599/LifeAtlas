# 当前工作状态

更新于 2026-12-01。源码位于 `C:\Users\lala\Documents\Codex\2026-11-13\https-chatgpt-com-share-6af655f8-a764\work\LifeAtlas`（分支 `build/verify-android`），构建缓存、测试产物与安装包位于 D 盘。架构设计、数据底层、Agent 引擎、视觉与交互全部围绕「原生自由 Agent + 简洁优雅体验」统一迭代。

> **发版硬性规范**：每次发版必须以 `:app:assembleStandaloneRelease`（R8 代码压缩 + 资源缩减 + `isDebuggable = false` + ART Baseline Profile）产出规范命名的 APK（`D:\ai-projects\LifeAtlas\outputs\LifeAtlas-v<ver>-c<code>.apk`），同步递增 `gradle.properties` 中的 `atlasVersionCode`（+1）与 `atlasVersionName`（及 `app/build.gradle.kts` 默认值），经 `aapt2 dump badging`（核验包名 `com.lifeatlas.app.newhost.test` 且无 `application-debuggable`）与 `apksigner verify`（锁定签名指纹不变）验收通过，完成 Git commit + 同名 tag 后，再通过 `Publish-GitHubRelease.ps1` 推送含详尽 Markdown 日志的 GitHub Release。当前正式版本：**`versionCode = 43` / `versionName = 0.4.11`**（`4.64 MB` 真 Release 包）。

## 防复发工程铁律（2026-11-27 沉淀，2026-11-29 扩充，后续每次改动必检）

1. **读写锁与网络锁彻底分离**：数据库读取/刷新（`loadMutex`）、本地快速写入（`localMutex`）与长耗时 AI 网络请求（`commandMutex`）严禁共用同一把锁或同一个顶栏 `busy` 状态，杜绝首页 AI 思考拖死其他页面同步与按钮。
2. **收支记录、分析与存款余额三方同源一致**：凡写入 `income`/`expense` 人民币收支的入口（AI `atlas.record`、首页快捷记录、手工新增/编辑表单），必须打通默认账户口径（`default_account_id/name` → 长期记忆默认账户 → 活跃账户预选 + 一键切换/显式 `noDefaultAccount`），防止记入收支统计却悬空不更新账户存款。
3. **时间轴与分析明细排序统一时钟兜底**：当天未显式传 `occurred_at` 的记录，排序 `clock` 必须以 `CASE WHEN date(created_at, 'localtime') = local_date THEN created_at END` 兜底，防止 SQLite `DESC` 把 `NULL` 沉到当日早间记录之下。
4. **对话库更新禁止 `CONFLICT_REPLACE`**：`HomeConversation` 更新已有 `turns` 行（收藏、回执刷新）必须原地 `UPDATE turns SET body = ? WHERE id = ?`，严禁 `CONFLICT_REPLACE` 重分配 `seq` 破坏时间顺序。
5. **配置项展示与编辑单一真相源**：快捷项自动推荐过滤（排除 `role=balance`、禁止 `role=accountChange`）必须在首页展示、管理弹窗初始勾选与设置摘要三处共用 `recommendedQuickChoices`，禁止双份过滤漂移。
6. **多模型协议统一收口 + 富文本思考渲染**：Responses API 统一在 `chatTurn` 入口强制流式，完整解析 `reasoning_summary_part.added/done`、`reasoning_summary_text.delta/done`、`reasoning_text.delta` 与双键工具流；思考正文统一复用 `ChatMarkdownText(compact=true, muted=true)`，禁止裸 `Text()` 暴露 `**` 星号。
7. **真 Release 交付 + Git 版本化 + 运行时数据自检**：禁止以可调试 `debug` 包作为正式交付，统一走 `release`（保留 `.test` 后缀与锁定证书、关闭 `isDebuggable`、开启 R8 与 `proguard-rules.pro` 保护枚举/Serializable/ViewModel）；每次发版先完成 Git 提交与打标；应用启动自动运行 `DataIntegrityChecker` 四项一致性核对。

## 最新实现概览（2026-12-01）

### 000000000000. 零臃肿自定义时间段 + 公平同期（To-Date）环比对比（`0.4.11 / c43` 已发布 GitHub Release）
- **零臃肿「自选时间段」（`AnalysisData.kt` / `Analytics.kt` / `MetricAnalysis.kt`）**：
  - 顶部保留极简 4 格 `日 | 周 | 月 | 年` 不增加第 5 格；点中间日历打开的任意周期弹窗右上角提供轻入口 **`自选区间`**，内置 **`近 7 天 / 近 30 天 / 近 90 天`** 一键捷径与原生「晨曦星图」双点起止连选月历；
  - 处于自定义区间时，中间日期条显示 `M月d日 – M月d日 · N天`，左右箭头自动按所选天数等步长翻页，点顶部 `日/周/月/年` 一秒切回标准周期；单指标分析超过 95 天自动按月聚合。
- **公平同期对比（To-Date）根治周一/月初/年初对比失真（`AnalysisData.kt` / `Analytics.kt` / `MetricAnalysis.kt`）**：
  - 当本周/本月/今年尚未走完时（`isPartialCurrentWindow == true`），`previousAnalysisWindow` 自动截取上一周期相同已过天数（周一比上周周一、周三比上周周一～周三、12 月 1 号比 11 月 1 号、跨月自动钳制至月末），并清晰标注「`较上周同期 / 较上月同期 / 较去年同期`」；完整历史周期继续与上一完整周期对比；自定义区间与紧邻等长前 N 天对比（「`较前同期`」）；
  - 同步将「先改代码跑单测汇报、待用户确认后再统一发版」节奏守则写入 `AGENTS.md`，JVM 单测增至 **143/143** 全绿。

### 00000000000. 全应用周期与日期选择器统一焕新为「晨曦星图」原生 UI（`0.4.10 / c42` 已发布 GitHub Release）
- **彻底重构分析页日 / 周 / 月 / 年周期选择器（`AnalysisData.kt` / `Analytics.kt`）**：
  - 根治「周」与「年」视图点日历却弹出单日系统选择器的反直觉缺陷，全应用分析视图（总览、单指标、星图、看板）共用一套原生「晨曦星图」周期选择器：
    - **日（`DayChoiceDialog`）**：原生单日网格月历 + 一键「回到今天」；
    - **周（`WeekChoiceDialog`）**：整周（周一至周日）整行高亮胶囊，点击整行直接切周 + 一键「回到本周」；
    - **月（`MonthChoiceDialog`）**：统一单层 4×3 月份网格 + 一键「回到本月」；
    - **年（`YearChoiceDialog`）**：规整 12 年分页 4×3 年份网格 + 一键「回到今年」。
- **全应用纯日期入口全面告别系统原皮日历（`Forms.kt` / `Timeline.kt` / `PlanModeUi.kt` / `PlanPreview.kt`）**：
  - 时间轴筛选起止日期、记账/文字编辑表单日期、单次计划截止日期、全局休假截止日期及多图预览批量改日期，全部统一切换至原生 `DayChoiceDialog`；规范同步写入 `AGENTS.md`，JVM 单测增至 **142/142** 全绿。

### 0000000000. 计划「需截图」一键发图/拍照直达 AI 验货打卡快道（`0.4.9 / c41` 已发布 GitHub Release）
- **计划页零摩擦直达验货闭环（`PlanModeEngine.kt` / `PlanModeUi.kt` / `MainActivity.kt` / `AtlasModel.kt`）**：
  - 新增 `planRequiresPhotoProof` 与 `buildPlanProofPrompt`：自动识别验收条件或标题中要求「截图 / 照片 / 拍照 / 凭证」的未完成计划；
  - 点击这类未完成计划的打卡圆圈时，弹出极简单层确认弹窗，支持一键 **「选截图交给 AI 验货」**（多图相册直选）或 **「拍照交给 AI 验货」**，同时保留「直接手动打卡」退路；所有未完成计划展开栏同步提供「发图验货」轻文字入口；
  - 选图/拍照完成后自动切回首页对话流并通过 `AtlasModel.submitPlanProofImages`（独立 `explicitAttachments` 通道）直接提交全部截图与自然中文验货指令，不混入、不误清首页原本未发完的文字草稿或附件；若当前 AI 忙则自动暂存至草稿防丢图；JVM 单测增至 **141/141** 全绿。

### 000000000. 真机使用深度体检专项修复：根治多图丢图、折叠冗余依据卡、余额卡去重与精准记账（`0.4.8 / c40` 已发布 GitHub Release）
- **彻底根治多图发送丢失第二张图（`AtlasModel.kt` / `ChatImageStore.kt` / `MainActivity.kt`）**：
  - `addAttachments(..., forceImage = true)` 对相册选图、拍照与图片分享强制归类为 `AttachmentCategory.IMAGE`，解决 Android 14+/Photo Picker 无扩展名或空 MIME URI 被误判为 `UNSUPPORTED` 丢图的问题；移除主线程同步 `resolveMetadata`；
  - 新增按附件 ID 追踪的并行后台落盘任务 `attachmentPrepJobs`，提交前先 `await()` 在途任务且图片统一走 `ChatImageStore.saveReadableCopy`（不再误走 `ChatAttachmentStore.saveAttachmentCopy`），`localCopies` 优先复用已落盘路径，`ChatImageStore.saveReadableCopy` 增加先单次落盘临时文件再解码的容错兜底，彻底消灭并发争抢 `content://` 临时授权导致丢图；
  - `submitAttachments` 与 `submitReplyJob` 通过 `collectDraftImageUris` 合并 `images` 与 `attachments` 图片 URI 有序并集；`MainActivity.absorbShareIntent` 同时兼容 `image/*` / `*/*` 与 `EXTRA_STREAM` + `clipData` 去重接收多图分享。
- **消除对话查询卡片刷屏、重复余额卡与重开 App 停在中间（`Results.kt` / `MainActivity.kt` / `HomeComposer.kt`）**：
  - 当 AI 已给出完整自然语言回答时，`QueryRecords`（查询记录列表）与 `ExplorationResult`（组合分析依据）默认折叠为与「已深度思考」同风格的极简可展开胶囊条，不再铺满整屏喧宾夺主，同时消除首页重开后异步撑高导致的滚动错位；
  - `QueryRecords` 展开列表内金额统一按收支方向套用翡翠青/珊瑚红语义色；
  - 新增 `retainedBalanceProjectionKeys` 按步骤自然序对同一账户余额卡严格去重（只保留最新推算项），并明确标注「当前实时余额 · 随最新流水自动更新」；
  - 移除紧贴每条用户气泡右侧的孤立菱形收藏图标，将带清晰中文的「收藏 / 已收藏」统一收纳至回复底部轻操作行与用户气泡长按菜单；同步增强 `ON_RESUME` 与异步落稳后的克制贴底校准。
- **多模态账单批量导入精度提升 + 内存峰值压降 + 细节收口（`Planner.kt` / `ChatImageStore.kt` / `HomeComposer.kt` / `PlanModeUi.kt` / `AndroidManifest.xml`）**：
  - `Planner.kt` 系统提示词强化批量账单导入必须逐笔填写精确发生日期 `date`、本地时刻 `occurredAt` 与辨识度 `recordTitle`（如「微信红包 · 来自 Karl」），对账补差额前先查近 48 小时流水防重；
  - `ChatThumbnailCache` 改为 8 MB 字节上限管理、`decodeThumbnail`/`decodeFull` 规范化 2 的幂次采样、`ImagePreviewDialog` 预览上限调优至 1600px，降低多图场景显存/RSS 峰值；
  - `AndroidManifest.xml` 开启 `android:enableOnBackInvokedCallback="true"` 适配 Android 15/16 预测性返回；`PlanModeUi.kt` 紧凑优化「近期小结」卡片排版；JVM 单测扩充至 **140/140** 全绿。

### 00000000. 极简原生 UI 回归 + AI 全应用真权限与语义自动验货 + 清理顶栏孤立按钮（`0.4.7 / v39` 已发布 GitHub Release）
- **AI 全应用可读 + 全权限操作 + 语义自动验货（`AtlasModel.kt` / `PlanningContext.kt` / `PlanModeStore.kt` / `AgentTools.kt` / `Planner.kt`）**：
  - 修复 `PlanningContext.forModel()` 遗漏透传 `planMode` 与 `recurringAndBudget` 的问题，完整注入活跃计划、自然语言验收条件（`criteria`，如「需截图」）、星辉与心愿、周期账单与月度支出预算；
  - `Planner.kt` 明确语义自动验货指令：用户发送日常文字或图片截图时，AI 自动对照未完成计划的标题与验收条件判断通过与否，达标即调用 `manage_plans(mode="complete", evidence=...)` 自动打卡加星辉并落库核验依据，不达标则清晰提示所缺条件；
  - `manage_plans` 补齐 `update` / `makeup` / `delete_reward` 与自动闹铃同步，新增 `manage_recurring` 工具赋予 AI 完整的周期账单与月度预算读写权限。
- **计划模式界面极简瘦身，回归原生「晨曦星图」视觉（`PlanModeUi.kt` / `SettingsPanel.kt`）**：
  - 彻底移除笨重的「自动打卡联动（指标/运算符/分钟换算）」套娃灰框，修复顶部输入框标签被裁切的问题；编辑弹窗精简为 5 项一屏舒展呈现（名称、频率、验收条件、星辉一行轻选 + 按需展开自定义、无框单行到点提醒），同时轻量化星辉英雄卡与数据管理自检卡。
- **消除顶栏神秘四芒星按钮误触强跳（`MainActivity.kt`）**：
  - 移除计划页、时间轴与分析页顶栏无文字的四芒星（`AtlasSymbol.Ai`）孤立按钮；分析页「让 AI 解读当前视图」以清晰中文移入右上角 `⋯` 分析工具菜单第一项。

### 0000000. 根基加固（真 Release R8 构建 + Git 版本化 + 数据自检）+ 计划模式 2.0 拆表重构 + 视觉精修（`0.4.6 / v38` 已发布 GitHub Release）
- **真正优化的 Release 构建与安全加固（`app/build.gradle.kts` / `app/proguard-rules.pro` / `Publish-GitHubRelease.ps1`）**：
  - 新增 `release` 构建类型，保持包名 `com.lifeatlas.app.newhost.test` 与锁定证书指纹 `d6726c1a...b6a94` 100% 一致（无损升级不丢数据），关闭 `isDebuggable`（防 USB 读库），开启 R8 代码压缩/优化与资源缩减并合入 Compose ART Baseline Profile（`baseline.prof`），APK 从 `30.21 MB` 降至 **`4.58 MB`**；
  - 补齐 `v0.4.5-c37` 与 `v0.4.6-c38` Git 基线提交与标签，`.gitignore` 隔离 `/android-user/` 与 `*.apk`，本地产物统一按 `LifeAtlas-v0.4.6-c38.apk` 规范命名。
- **运行时数据一致性自检与真实对话回归集（`DataIntegrityCheck.kt` / `AtlasModel.kt` / `SettingsPanel.kt` / `docs/eval-conversations.json` / `Run-RealModelEval.ps1`）**：
  - 启动后台异步核对 4 项核心口径（账户推算余额 vs 实测 + 绑定流水、近 30 天时间轴 vs 分析页条数、星辉余额 vs 全量账本流水与孤立日志、活跃记录 vs 有效事件），正常零打扰、异常即提醒，并在「我的 → 数据管理」提供完整明细与「立即自检」；
  - 建立 40 句真实用户对话回归集（`docs/eval-conversations.json`）及独立真模型验收脚本（`D:\ai-projects\LifeAtlas\tooling\Run-RealModelEval.ps1`）；JVM 单测扩充至 **134/134** 全绿。
- **计划模式 2.0 底层拆表、联动打通与反劝退机制（`AtlasStore.kt` v13 / `PlanModeStore.kt` / `PlanModeEngine.kt` / `PlanModeUi.kt` / `Actions.kt` / `Analytics.kt` / `AgentTools.kt`）**：
  - 数据库升级至 `schemaVersion = 13`，将计划模式拆出 4 张正规表（`atlas_plans`、`atlas_plan_logs`、`atlas_starlight_ledger`、`atlas_starlight_rewards`），自动无损迁移 v0.4.5 旧 JSON、永久保留全量星辉流水（移除 180 条截断）、行级事务杜绝并发覆盖，自动随 JSONL/ZIP 备份恢复；分析页「时段概览」新增 SQL 统计的「计划达成」完成率摘要；
  - 计划支持绑定指标与达标条件（如「运动时长 ≥ 30 分钟」，`Actions.record` 落库含当日累计达标自动打卡加星辉）以及一键挂载现有系统真闹铃（`atlas_reminders` + `setAlarmClock`）；
  - 重做反劝退结算：新增「月度星盾」（每月首漏免扣保连胜）、单计划/全局「请假冻结」保连胜，多日回归按单计划上限 2 次与全局封顶 60 星辉温和结算，并以顶部「这几天小结」支持一键「请假返还」或「补记」。
- **时间轴与对话体验 3 项细节精修（`AtlasComponents.kt` / `Timeline.kt` / `Results.kt` / `MainActivity.kt`）**：
  - 彻底移除时间轴副标题中的「变动值 / 当时值」内部词，改为「收入 / 支出 / 转账 / 余额快照 / 时长 / 实测」；
  - 收入自动展示 `+` 号 + 翡翠青 + 独立入账箭头 `AtlasSymbol.Income`，支出展示 `-` 号 + 珊瑚红 + 独立出账箭头 `AtlasSymbol.Expense`，转账采用海蓝双向箭头；
  - 对话回复下的独立「存为常用洞察」大按钮优雅收进底部轻操作行（`存为洞察 · 复制 · 重试 · 撤销`）。

### 000000. 「星辉计划模式」+ 全应用流畅度 8 项深度优化（`0.4.5 / v37` 已发布 GitHub Release）
- **「星辉」计划模式与积分星阶体系（`PlanModeEngine.kt` / `PlanModeUi.kt` / `AtlasModel.kt` / `AgentTools.kt` / `Planner.kt` / `MainActivity.kt` / `AtlasComponents.kt`）**：
  - 底部导航升级为 5 入口（`输入 · 计划 · 时间轴 · 分析 · 我的`），内置独立「星辉」积分与 6 阶成长星阶（`暗夜蓄光 → 微光启程 → 晨星初现 → 星轨行者 → 织星匠人 → 晨曦领航`）；
  - 支持 **单次（`ONCE`）/ 每日（`DAILY`）/ 每周（`WEEKLY`）** 三种计划模式与 4 档奖惩预设/自定义分值；完成即加星辉并绽放星芒、再点可撤销、未完成主动扣分或逾期跨天/跨周幂等自动结算扣分、近期漏卡支持一键「补记完成」冲正扣分并返还奖励；
  - 内置「星辉心愿池」（自定义奖励兑换闭环）与透明「星辉流水账本」，零 schema 升版风险持久化于 `atlas_preferences`（自动随 JSONL / ZIP 备份恢复）；
  - 新增原生 AI 工具 **`manage_plans`**，支持在首页自然对话直接创建、查询、打卡、结算计划与兑换心愿。
- **全应用流畅度 8 项核心根治（`DesignSystem.kt` / `AtlasMotion.kt` / `AtlasComponents.kt` / `MainActivity.kt` / `Timeline.kt` / `Results.kt` / `HomeComposer.kt` / `ChatImageStore.kt` / `AtlasModel.kt`）**：
  - 将 `ANIMATOR_DURATION_SCALE` 观察器收敛至根 `AtlasTheme` 单一 `LocalMotionEnabled` 提供，彻底消除每控件重复 `ContentObserver` 注册与主线程同步 Binder IPC；
  - `MainActivity` 根作用域改为细粒度 `themeSpec` 流订阅 + `LaunchedEffect` 替代 `SideEffect`，打字与流式输出零整树重组与零 `requestApplyInsets`；
  - `AtlasGlyph` 全图标矢量路径静态缓存零每帧分配；底部导航与 `AtlasPeriodTabs` 指示滑块改用 GPU `graphicsLayer { translationX }`；切页动画提速至 150ms 并消除静态离屏图层；
  - 时间轴照片墙重构为真 `LazyColumn` 按行懒加载，缩略图缓存扩至 96 张；对话回执与时间轴卡片缓存解析值（去除 `remember(result.toString())`）、图片存在检查移至 IO 线程、`onResume` 无变更时 0ms 跳过冗余全库重查。

### 00000. 5 项架构与核心产品能力全面落地 + 首个正式 GitHub Release 发布（`0.4.4 / v36`）
- **核心模块减债无损拆分 + 自适应思考 & 历史图片按需内联（`ResponsesProtocol.kt` / `ExecutionSummary.kt` / `Planner.kt` / `AtlasModel.kt` / `SettingsPanel.kt`）**：
  - 将原 2,151 行 `Planner.kt` 中的协议类型/Responses 请求构造/SSE 流解析抽入 `ResponsesProtocol.kt`，将执行回执摘要与计划解析抽入 `ExecutionSummary.kt`，`Planner.kt` 精简至 1,216 行；
  - 新增 `ThinkingLevel.AUTO`（「自适应思考（推荐）」），由 `resolveEffectiveThinkingLevel` 按输入复杂度自动分流（简短快记走 `LOW` 极速响应，分析/对账/多图/附件/长句自动升 `HIGH`，手动固定档位 100% 尊重）；
  - 新增 `shouldInlineHistoryImages` 按需历史图片内联策略：日常纯文字快记不再重复上传旧轮大图，提及上文/图片/补记或上轮发图尚未落库时自动内联原图。
- **全量 ZIP 归档备份与恢复（`FullBackupArchive.kt` / `HomeConversation.kt` / `AtlasStore.kt` / `AtlasModel.kt` / `MainActivity.kt` / `SettingsPanel.kt`）**：
  - 支持一键导出 `.zip` 完整归档（打包 `manifest.json` + `atlas-data.jsonl` + `conversation-turns.json` 含星标与顺序 + `event-media-index.json` + `media/` 本地照片原图）；
  - 恢复入口通过 ZIP 魔数智能识别 `.zip` 完整归档与 `.jsonl` 轻量备份，内置 Zip Slip 路径穿越拦截、自动本地恢复点、照片路径重写还原与全库刷新。
- **周期性固定账单 & 月度支出预算水位线（`RecurringRules.kt` / `AtlasModel.kt` / `SettingsPanel.kt` / `Analytics.kt`）**：
  - 复用 `atlas_preferences` 实现零 schema 升版风险持久化（天然随备份导出与恢复）；
  - 支持在「我的 → 周期账单与预算」管理每月固定开销（月底日期自动钳制如 31 号在 2 月落 28/29 号，启动与 `ON_RESUME` 按 `YYYY-MM` 幂等自动入账防重）；
  - 支持配置月度总支出预算，分析页「收支」下方展示克制的晨曦星图预算进度条、百分比与剩余日均可用额。
- **账户对账健康度一瞥提示（`Cashflow.kt` / `AnalysisRecords.kt` / `AtlasStore.kt` / `Analytics.kt`）**：
  - 自动检测近期未关联资金账户的人民币收支与同日待核对流水，在分析页总资产卡底部柔和提示并支持点击一键下钻 `AnalysisRecordKind.UNLINKED_CASHFLOW` 列表点开补绑账户。
- **GitHub Releases 全自动发布打通**：已通过细粒度专用发布令牌（仅存本机仓库外私有路径 `D:\ai-projects\LifeAtlas\signing\github-token.txt`）推送 `v0.4.4-c36` 正式 Release（含 APK、`latest.json` 与详细更新说明）。

### 0000. 官方 GitHub Releases 应用内安全更新（OTA）+ 签名密钥独立固化（`0.4.3 / v35`）
- **应用内检测、下载与无损安装（`AppUpdater.kt` / `SettingsPanel.kt` / `MainActivity.kt` / `AtlasModel.kt`）**：
  - 启动后台 4 小时限流静默检测 +「我的 → 关于与更新 → 检查更新」手动入口（品牌卡同步展示当前版本号 `v0.4.3`）；
  - 对接公开仓库 `https://api.github.com/repos/Azi599/LifeAtlas/releases/latest`（支持 `latest.json`、Release 正文隐藏元数据与 GitHub 原生资产 `digest: sha256:...` 三重解析），使用构成主义 Markdown 完整渲染分项更新日志；
  - 下载全链路安全防护：**仅允许 HTTPS** → 实时进度条与随时取消 → **SHA-256 哈希强校验** → `PackageManager.getPackageArchiveInfo` 校验包名一致且 `versionCode` 严格高于当前版本（防损坏包与防降级）→ 引导未知来源权限并在 `ON_RESUME` 自动续接 `FileProvider` 系统安装器平滑升级。
- **签名密钥永久锁定与一键发版脚本（`app/build.gradle.kts` / `D:\ai-projects\LifeAtlas\tooling\Publish-GitHubRelease.ps1`）**：
  - 将现有手机已安装同源签名密钥独立备份至 `D:\ai-projects\LifeAtlas\signing\atlas-local-signing.keystore`（证书 SHA-256：`D6:72:6C:1A:97:3A:5A:CF:92:A6:A3:C0:97:7A:AE:AB:89:0A:2A:C9:35:59:D4:A1:B7:15:B7:4D:C2:5B:6A:94`）并在 Gradle 显式锁定，杜绝清理构建缓存后签名不一致；
  - 新增 `Publish-GitHubRelease.ps1` 一键发布 APK 与 `latest.json` 到 GitHub Releases，并强制校验非空更新说明（禁止空日志发版）。

### 000. 毫秒级同步解耦 + 账目/时间轴一致性根治 + GPT 思考深度适配 + 全应用体检全修（`0.4.2 / v34` 已全量验证并覆盖正式包）
- **毫秒级同步与非阻塞体验（`AtlasModel.kt` / `MainActivity.kt`）**：拆分 `loadMutex`（刷新/提交订阅/时间轴筛选）与 `localMutex`（本地记账、编辑、撤销、提醒等）与 `commandMutex`（AI 请求），拆分 `aiBusy` / `localBusy`；首页 AI 深度思考期间，时间轴/分析/提醒/空间顶栏不再出现虚假加载进度条，筛选、翻页、本地记录编辑与提交毫秒级同步生效。
- **记录、分析、存款、时间轴四方彻底对齐（`Cashflow.kt` / `AtlasStore.kt` / `Actions.kt` / `AtlasModel.kt` / `HomeComposer.kt` / `Forms.kt` / `Analytics.kt`）**：
  - `inferAccountFromMemoryEntries` 与 `resolveConfiguredDefaultAccountRef` 打通长期记忆默认账户（如 `memory.daily_expense_account`），快捷记录展开栏新增紧凑账户胶囊（`入账/扣款：微信存款 / 银行卡 / 不绑账户`，默认自动预选），手工新增 `RecordDialog` 与编辑 `EditFactDialog` 同步支持查看与切换扣款/入账账户（可一键补绑历史悬空收支）；
  - `AtlasStore.timeline()` 与 `analysisRecords()` 对当天无 `occurred_at` 记录按当天 `created_at` 排序兜底，晚间无时刻记录不再沉到早间记录下面；
  - `Analytics.kt` 总览 `OverviewSummaryRow` 副标题升级为最多 2 行，彻底消灭 `净额 -22.…` 金额截断，同时支持 `ON_RESUME` 跨天自动切日与切子视图自动回顶。
- **GPT Responses API 思考过程深度适配（`Planner.kt` / `ChatMarkdown.kt` / `HomeComposer.kt` / `Results.kt`）**：
  - `chatTurn` 入口统一强制 Responses API 开启 `stream = true`；`buildResponsesApiBody` 优先请求 `summary: "detailed"` 并在 400/422 时按 `xhigh → high → summary:auto → 剥离 summary → 剥离 reasoning` 阶梯降级；
  - `parseResponsesSseStream` 完整支持 `response.reasoning_summary_part.added/done`（自动补双换行段落分隔）、`response.reasoning_summary_text.delta/done`、`response.reasoning_text.delta` 与多工具 `item_id + output_index` 双键映射；
  - `LiveThinkingPanel` 新增实时章节标题提取（`extractLatestThinkingHeadline`）与运行秒表，且与 `ReasoningDisclosureBar` 统一升级为 `ChatMarkdownText(compact = true, muted = true)` 构成主义 Markdown 渲染，彻底告别满屏裸露 `**` 星号。
- **全应用体检 7 项隐患一并清零**：
  - `HomeConversation.kt` 移除 `CONFLICT_REPLACE`，改用原地 `UPDATE` 永久锁死历史对话 `seq` 顺序；
  - `MainActivity.kt` 封装 `scrollWorkspaceToBottom`（`Int.MAX_VALUE / 4` 双帧贴底校准）并监听 `ON_RESUME`，解决切回 App 跳到中间与回底按钮停在长卡片顶部的问题（上滑看历史绝不抢滚）；
  - `QuickRecordPrefs.kt` / `HomeComposer.kt` 统一 `recommendedQuickChoices` 单一真相源，并排除内部流水副指标 `role == "accountChange"`；
  - `Settings.kt` / `SettingsPanel.kt` 消除 `AiSettings` 主线程重复 KeyStore 解密，并在「我的 → AI 与模型」展示零解密模型摘要（如 `ChatGPT · gpt-6-luna`）；
  - `ReminderAlarms.kt` `sync()` 单条提醒解析包 `runCatching` 隔离容错，单条脏数据不波及其余闹铃；`Actions.kt` 修复 `editRecord` 联动流水残留的 `RoundingMode.UNNECESSARY`。

### 00. 输入框发送秒清 + 真闹铃模式修复 + OpenAI 官方 ChatGPT OAuth 登录（`0.4.0 / v32` 已实测修复并覆盖正式包）
- **OpenAI OAuth 真机回调彻底加固（`OAuthKeepAliveService.kt` / `OpenAiOAuth.kt` / `AtlasModel.kt` / `SettingsPanel.kt` / `AndroidManifest.xml`）**：
  - 针对 vivo OriginOS 后台墓碑冻结导致 `127.0.0.1:1455` 回调无法被 `accept()` 超时的实测根因，新增短时前台保活服务 `OAuthKeepAliveService`（Android 14+ 原生 `foregroundServiceType="shortService"`，授权完成/取消/超时立即销毁）；
  - `OpenAiOAuth.awaitLoopbackCallback` 改为多协程并发接管连接，彻底免疫 Chromium/vivo 浏览器 0 字节预热空连接（preconnect），完整读取 HTTP 请求头并优雅半关闭（`shutdownOutput()`）避免 `TCP RST`；
  - 新增分阶段 UI 状态提示与登录成功后自动保存 OpenAI Responses 接口配置。
- **发送瞬间 0ms 清空输入框文字与图片（`AtlasModel.kt`）**：`submitInput` 在进入后台协程前即完成草稿快照并立刻同步清空 `draft`（含 `settings.prefs`）、`reply` 与已提交的 `images` / `attachments`；仅在发前本地附件校验失败或部分坏附件跳过时回填对应草稿/失败项，`readImages` 改为读取快照列表，彻底消除发送中底栏残留待发文本或图片的问题。
- **提醒全部 Bug 修复 + 真闹铃模式（`ReminderAlarmActivity.kt` / `ReminderAlarms.kt` / `Reminders.kt` / `AtlasStore.kt` / `Actions.kt` / `AndroidManifest.xml`）**：
  - 调度全面切换为系统闹钟级 **`AlarmManager.setAlarmClock`**（豁免 Doze / App Standby / 省电限流，兼容 vivo OriginOS），早到容差放宽至 60 秒防止提前唤醒静默丢弃；
  - 新增 `ReminderAlarmService`（`AudioAttributes.USAGE_ALARM` 闹钟声道循环响铃 + 波形震动 + 高优全屏通知 `atlas_reminder_alarms_v2` + 2 分钟自动静音保护）与 `ReminderAlarmActivity`（锁屏亮屏全屏构成主义响铃界面，支持关闭闹铃、5 分钟贪睡与一键顺手记录）；
  - `atlas_reminders` 表无损新增 `alarm_mode`（老数据自动迁移默认开启真闹铃），弹窗支持「闹铃响铃 / 普通通知」切换；
  - 修复每周 7 个星期芯片横向挤裁 Bug（改为 7 个紧凑圆角药丸）、时间 `HH:mm` / `HH:mm:ss` 格式兼容与报错透传；提醒页新增 Android 14+ 全屏通知权限引导与一键 **「试响闹铃」**。
- **OpenAI 官方「Sign in with ChatGPT」（SIWC）动态 OAuth 2.0 登录 + 原生 Responses API（`OpenAiOAuth.kt` / `Planner.kt` / `Settings.kt` / `SettingsPanel.kt` / `AtlasModel.kt`）**：
  - 基于 `https://auth.openai.com/oauth/authorize`（`client_id=dynamic_agent_client`、PKCE S256、`127.0.0.1:1455` 优先回环回调、`chatgpt.tokens.use.direct`、自动持久化返回的 `oaiapp_...` 客户端与 AndroidKeyStore AES-GCM 加密令牌、401 与过期前自动 `refresh_token` 续期）；
  - `Planner.kt` 原生支持 `/v1/responses` 协议（`instructions`、`input_text`/`input_image`/`output_text`/`function_call`/`function_call_output`、扁平 `tools`、`reasoning.effort` + `summary:auto`、语义化 SSE 流 `parseResponsesSseStream` 与同步兜底 `parseResponsesTurnResponse`）；
  - 「AI 与模型」顶部新增「使用 ChatGPT 账号登录」卡片并优化 Gemini（Google AI Studio API Key）预设说明。

### 0. 应用体验与分析洞察 10 项全量升级（已实测验收并直接覆盖正式包）
- **分析页默认周视图 + 自动上期环比胶囊（`AnalysisData.kt` / `Analytics.kt` / `MetricAnalysis.kt`）**：总览「时段概览」默认展示「周」视图避免晨间空态；收支、时间分配、记录活动与单指标顶部大卡均自动计算上一周期对照并展示克制柔和的环比微胶囊（如 `较上周 ↓64%`、`较上周 -24 小时 41 分钟`，无上期数据时静默隐藏）。
- **分析页真实上下文同步，顶栏四芒星「一键 AI 解读」真正指哪打哪**：`Analytics` 实时向上同步 `AnalyticsViewContext`（视图类型、单指标/资产组/自定义看板名、具体日期区间、星图左右轴与 `r` 值及滞后天数），`buildAnalyticsAiPrompt` 据此生成精准解读指令。
- **「星图 · 双轴关联」跨天滞后分析 + 一键互换（`StarMapCorrelation.kt`）**：支持 `同日对比` / `前日 → 次日` 滞后 1 天对齐计算皮尔逊相关系数与双日焦点明细；左右轴中间新增圆形 `⇄` 一键互换按钮；自动推荐双轴优先挑选不同标题的跨领域指标。
- **图表均值虚线内嵌标值 + 工作日/周末节律条（`AnalysisCharts.kt`）**：均值虚线右侧绘制半透明 `均 ...` 微标；按日样本 ≥ 5 天且覆盖工作日与周末时，纯本地零费用自动展示「工作日均 X · 周末均 Y」节律对比条。
- **总资产英雄卡比例构成彩条 + 常用账户直显（`Analytics.kt`）**：各资产组总额下方内嵌按组内成员精准配色的 5dp 圆角比例构成条；账户数 ≤ 4 时默认柔和展开精简行并附「实测昨日 / 实测 N 天前」轻提示。
- **本地今日简报补齐日均波动（`LocalBriefingEngine.kt`）**：`ALLOCATION` 时长/作息类指标（如睡眠）改按有效日均值对比近 7 天与前四周（`computeDailyAverageShiftRatio`），避免漏记日误报。
- **首页流式智能跟底 + 悬浮回底胶囊 + AI 回复统一轻操作条（`MainActivity.kt`）**：新回合/发送消息始终滚底，流式输出仅在靠近底部时跟随、用户上滑翻阅历史不抢滚并在右下方浮现极简圆形 `↓` 回底胶囊；每轮 AI 回复底部整合低打扰微操作行（`复制`、最新轮次 `重试` 与可逆操作 `撤销`）。
- **全屏沉浸式真手势图片预览（`HomeComposer.kt`）**：`ImagePreviewDialog` 升级为黑曜石全屏沉浸预览，支持 1x–4x 双指捏合缩放、单指拖拽漫游、双击 1x↔2.5x 切换与悬浮控制条。
- **时间轴关键词检索 + 快捷项重名彻底消歧（`AtlasModel.kt` / `AtlasStore.kt` / `Timeline.kt` / `MainActivity.kt`）**：时间轴筛选面板新增关键词输入，同步检索指标名、原话、备注字段及照片说明；快捷胶囊按空间、单位及短码逐级消歧，杜绝重复同名胶囊。

### 1. 真机反馈根治：原生多轮历史图片上下文 + 永不吞掉 AI 查询回复
- **真正的多轮 `messages` 与跨轮图片记忆**：`AtlasModel.buildHistoryMessagesForModel` 将最近 6 轮对话组装为标准 OpenAI `user` / `assistant` 消息序列，自动为最近含图片的 2 轮（最多 3 张）附带 1024px 压缩本地原图，跨轮追问「把上面图里的睡眠也记一下」「我上面发了啊」模型直接可见上轮原图；`Planner.kt` 内置 `stripHistoryImagesFromBody` 协议级降级，遇仅支持单图的中转站返回 400/413/422 时自动剥离历史图保住当前轮图片与全部对话文字；`ImageText.dataUrl` 显式统一转换 `ARGB_8888` 软件位图兼容 HDR/10-bit 截屏。
- **清晰自然的图文协同与诚实原则**：移除旧系统提示中过时的 OCR 文案与空壳字段，明确图文混发时默认一并识别处理图内核心数据与文字补充项，查不到/看不到直接坦诚告知绝不编造。
- **根治 `Results.kt` 隐藏 AI 自然答复**：彻底移除残留的 `hideStaticAnswer`（`hasLiveReplayOnly` / `hasCardQuerySummary`）对 `answer` 的隐藏，保证每轮查库后 AI 的 Markdown 回复完整呈现，同时查询卡片在已有自然回复时自动隐藏重复机器摘要行，干净呈现可点击依据卡片。

### 1. 彻底断舍离旧工程废墟与大幅瘦身安装包
- **移除本地离线 OCR（MLKit）**：拆除 `com.google.mlkit:text-recognition-chinese:16.0.1` 及 4 架构 `.so`/离线模型，`ImageText.kt` 精简为纯高清多模态编码器，选图秒级就绪不再阻塞 45 秒；APK 体积由 **83.85 MB 暴瘦至 27.58 MB（减重 56.27 MB / -67.1%）**，其中 `lib/` 原生库由 41.5 MB 降至 **0.04 MB**。
- **清理仓库与源码旧残渣**：删除废弃 `server/`、`work/`、旧 CI 工作流与历史验收脚本、孤儿目录 `attachment/staging/`；删除 `Updater.kt`、`IconGallery.kt`、`PluginWizard.kt`、`PluginTemplate.kt`、`PageBuilder.kt`、`MultimodalSlotPlanner.kt`、`OfflineReceipt.kt`、`InputEvidence.kt`；`Offline.kt` 由 3,604 行瘦身至 115 行；移除设置页旧「应用更新」、常驻「导出导入异常」、旧「新建工作流」与「新建/编辑页面」入口及主题页底部图标调试展板；桌面应用名由 `Life Atlas 实测` 焕新为 `Life Atlas`（保留原包名与调试签名支持无损覆盖升级）。

### 2. 6 大用户体验升级（全部实测验收）
- **对话原生构成主义 Markdown 富文本渲染（`ChatMarkdown.kt`）**：零第三方重依赖，支持标题（鸢尾竖条节奏）、粗斜体、行内代码胶囊、无序/有序列表、引用块、代码块、全宽自适应轻量表格与自由划选复制，流式半截语法容错无闪烁。
- **回复正文真流式打字 + 自动收折思考**：`parseSseStream` 新增 `onContentDelta`（实时流式推送自然正文，自动过滤原始 JSON 工具协议）；正文开始流式输出时，`LiveThinkingPanel` 自动收折为单行「✦ 已完成思考 · 展开」，下方紧接构成主义 Markdown 逐字铺开。
- **记住偏好微标签**：模型调用 `user_memory` 保存长期偏好后，在回复下方呈现极淡雅的构成主义胶囊 `✦ 已记住：<标签>`，点击直达「我的 → AI 与模型」管理长期记忆。
- **系统级「分享到 Life Atlas」直达录入**：`AndroidManifest.xml` 注册 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`（`text/plain`、`image/*`），微信、支付宝、相册与浏览器分享文字或图片直接拉起首页并就绪于输入区。
- **对话消息轻交互**：长按任意用户气泡弹出轻量菜单，支持 **「复制文字 / 编辑重发 / 删除此轮」**（同步持久化删除 `HomeConversation` 对应轮次）。
- **分析页 & 时间轴「一键让 AI 解读当前视图」+ 时间轴单手轻滑操作**：分析页与时间轴顶栏新增四芒星按钮，带着当前聚焦指标或筛选时段一键跳回首页发起个性化洞察；时间轴未展开卡片支持 **右滑编辑/展开、左滑删除并弹出底部撤销 Snackbar**（组合事件左滑带安全确认）。

### 3. 「把大脑交还给模型」原生自由 Agent 引擎
- 全协议 6 档思考等级（`关闭 / 低 / 中 / 高 / 超高 / 默认` + `xhigh → high → 剥离 → 关闭流式 → 纯 JSON` 阶梯降级）；
- 11 组原生 OpenAI Function Calling 工具 + 执行核验真闭环 + 写后真实 `financialOverview` 回传；
- 跨会话长期记忆（`user_memory`）与新对话静默后台隐藏交接文档（`internal.session_handoff`）；
- 底座加固：多小数 `HALF_UP`、全时段跨午夜对齐、`atlas.writeFile` `append: true`、只读与未落库瞬断退避重试。

## 最新验证与安装包状态

- **离线编译与全量 JVM 单元测试**：`:app:testStandaloneDebugUnitTest :app:assembleStandaloneDebug :app:assembleStandaloneDebugAndroidTest --offline --no-daemon` **`BUILD SUCCESSFUL`**（**125/125** 单元测试全绿，含星辉计划模式单次/每日/每周打卡、撤销、逾期幂等自动扣分、补记冲正、连胜、心愿兑换、自适应思考、全量 ZIP 归档、周期账单、月度预算与 OTA 校验等防复发单测）。
- **隔离模拟器实机验证**（`emulator-5554` / `lifeatlas34`，验证完毕模拟器已彻底退出清零 `REMAINING_EMU_PROCS=0`）：
  - `AgentFreedomAndroidTest`：**4/4 PASS** ✅（含新增 `conversationOrderTimelineClockAndMemoryAccountConsistency` 真 SQLite 一致性验收）
  - `CaptureTest`：**3/3 PASS** ✅
  - `VisualShowcaseTest#captureV9GptThinkingQuickAccountAndConsistencyShowcase`：**1/1 PASS** ✅
- **高清实拍审图归档（D 盘）**：
  - 本轮同步/对账/GPT 思考实拍（`D:\antigravity-projects\LifeAtlas-UI-Audit\screenshots-v9-sync-gpt\`）：图 35（GPT 实时思考 Markdown + 章节标题）、图 36（GPT 思考折叠展开 + 快捷记录账户胶囊）、图 37（快捷入账 10 元后微信存款 677.28 / 总资产 6779.28 与收支净额 -22.76 完整无截断）、图 38（时间轴顶栏清净 + 当天正确倒序）
  - 前序归档：`screenshots-v7-exp\`（图 25–30b）、`screenshots-v6-ux\`（图 21–25）、`screenshots-v5-native-agent\`（图 19–20）、`screenshots-v4-elegance\`（图 17–18）

### 安装包校验信息

| 类型 | 路径 | 大小（字节） | 版本 | 修改时间 | SHA-256 |
| --- | --- | --- | --- | --- | --- |
| **最新正式交付包（已同步 GitHub Release `v0.4.11-c43`，真 Release R8 + ART Baseline Profile）** | `D:\ai-projects\LifeAtlas\outputs\LifeAtlas-v0.4.11-c43.apk` | `4,863,720`（4.64 MB） | `0.4.11 (c43)` | `2026-12-01` | `d836142463ceb86afd4f2b63dbf8a88bdfe48b726d5a6c028ded71e41fe7959c` |
| **构建产物包（与正式包同源一致）** | `D:\ai-projects\LifeAtlas\build\app\outputs\apk\standalone\release\app-standalone-release.apk` | `4,863,720`（4.64 MB） | `0.4.11 (c43)` | `2026-12-01` | `d836142463ceb86afd4f2b63dbf8a88bdfe48b726d5a6c028ded71e41fe7959c` |
