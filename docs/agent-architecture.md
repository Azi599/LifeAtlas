# Life Atlas 原生 Agent 架构原则

更新于 2026-11-29。

## 一、核心理念：把大脑交还给模型

Life Atlas 本质上是一个**内置在个人生活数据应用中的原生 Agent**：

- **信任模型自主判断**：模型本身足够聪明，应用只负责把个人生活数据化的原子工具箱、完整真实的上下文视野与原子事务保障干净地交给它。**不通过业务硬拦截、字面数字白名单、中文词表禁令或篡改模型答复来替模型做决定**——靠代码穷尽业务兜底终有尽头，反而会让应用退化僵化。
- **底座纯技术保障**：SQLite 原子事务、一键撤销、实测锚点+归属流水统一推算、除法精度安全四舍五入（`HALF_UP`）、跨午夜时段兼容、文件安全追加（`append: true`）以及只读/未落库前的网络瞬断自动重试。

## 二、核心架构

### 1. 全协议 6 档思考等级（`ThinkingLevel`）与阶梯降级
- 在「我的 → AI 与模型」提供 2×3 构成主义胶囊矩阵：**`关闭 / 低 / 中 / 高 / 超高 / 默认`**。
- 按协议自动下发：
  - OpenAI / Gemini OpenAI 兼容 / OpenRouter：`reasoning_effort`（`"none" | "low" | "medium" | "high" | "xhigh"`）；
  - 通义千问 DashScope：`enable_thinking` + `thinking_budget`（`1024 / 4096 / 16384 / 32768`）；
  - DeepSeek：`thinking: {type: "enabled" | "disabled"}`，多轮工具调用完整保留 `reasoning_content`；
- **阶梯自愈降级**：超高档位遇到仅支持到 `high` 的接口返回 400/422 时，优先自动阶梯降级为 `high` / `16384` 重试，保留深度思考；仍不支持才依次剥离思考字段、关闭流式或降级纯 JSON 工具协议。

### 2. 流式思考过程展示与无思考微进度回退
- 请求默认开启 OpenAI 兼容 SSE 流式解析（`stream: true`，自动无缝兼容非流式 JSON 响应），实时捕获 `reasoning_content` / `reasoning`。
- **有思考过程时**：推理进行中柔和实时展示限高可滚动的思考微卡片；完成后自动折叠为一行极简的 **「已深度思考 · 查看过程」**，随对话持久化，随时可点开复盘。
- **无思考过程时**：不显示空思考框，自动回退为克制的单行实时微进度（如 `正在思考…` → `正在核对财务数据…` → `正在读取工作区文件…` → `正在写入数据…`）。

### 3. 全知上下文视野 + 全应用真操作权限 + 语义自动核验闭环
- 每轮对话通过 `PlanningContext.forModel()` 干净注入完整实时状态：`objects`（指标/空间/看板）、`workspaceFiles`（已有文件短代号清单 `f1/f2`）、`financialOverview`（系统当前真实总资产与各账户构成）、`planMode`（星辉余额/星阶、免扣盾与休假状态、全部计划及自然语言验收条件 `criteria`、心愿池）、`recurringAndBudget`（月度支出预算与全部周期账单规则）、`reminders`、`activeTimers`、`userMemories`（跨会话长期偏好）与 `sessionHandoff`（隐藏会话交接文档）。**硬性约束**：后续每新增用户可操作模块，必须同步透传 `PlanningContext` 并由单测锁死。
- 提供 13 组高内聚原生 OpenAI Function Calling 工具（`query_records`、`check_finance`、`explore_data`、`explore_sources`、`analyze_data`、`search_objects`、`workspace_files`、`check_utilities`、`user_memory`、`manage_plans`、`manage_recurring`、`commit_plan`、`ask_user`），覆盖应用内全部用户可读/可写能力（支持最多 12 轮自主循环与 5 次遇错自修）。
- **语义自动验货机制**：用户发来日常文字、记录或图片截图时，模型自动对照 `planMode.plans` 中未完成计划的标题与 `criteria`（如「需截图」「睡眠满 7 小时」）做语义核验——达标即调用 `manage_plans(mode="complete", evidence=...)` 直接打卡加星辉并写明依据，未达标不瞎通过并友好提示缺哪一项，彻底替代笨重的机械阈值表单。
- **执行 → 核验真值闭环**：普通非破坏性 `commit_plan` 在同一 Agent 线程中原子落库；对涉及财务结构变动、多步任务或未预设答复的操作，将真实执行回执与写后最新 `financialOverview` 直接喂回同一对话线程，让模型亲眼核对真实落库结果后再续写文件、纠偏或用真实数字自然作答（批量删除与图片小票核对保留确认卡）。

### 4. 跨会话长期记忆 + 新对话隐藏交接文档
- **长期记忆（`user_memory`）**：复用本地 `atlas_preferences`（`memory.*` 命名空间），用户说「记住……」「以后不要……」「以后默认……」时自动沉淀，每次对话自动加载，并在「我的 → AI 与模型」下方完全透明可查、可增、可删。
- **隐藏会话交接文档（`internal.session_handoff`）**：点击首页「新对话」瞬间切到全新空白界面，后台静默由当前模型把刚刚结束的对话与上一份交接摘要压缩为精炼的内部交接文档（**不显示在聊天界面，不进入用户文件列表，不污染撤销栈**）；新对话开启时悄悄注入上下文，实现无感跨对话默契接力。
