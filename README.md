# Life Atlas

Life Atlas 是本地优先、原生 Agent 驱动的 Android 个人生活数据化应用。通过单一自然对话入口与文字、图片、文件完成日常记录、账务核对、时间追踪、跨领域分析与持续文档维护，底部固定四个入口：**输入、时间轴、分析、我的**。

技术栈：Kotlin、Jetpack Compose、Material 3（晨曦星图 · 构成主义视觉与动效）、SQLite，最低支持 Android 12（API 31）。

## 文档导航

- 架构与开发守则：[AGENTS.md](AGENTS.md)
- 原生 Agent 架构原则：[docs/agent-architecture.md](docs/agent-architecture.md)
- 产品基线：[docs/product-baseline.md](docs/product-baseline.md)
- 视觉与动效规范：[docs/design-system.md](docs/design-system.md)
- 当前工作状态：[docs/working-state.md](docs/working-state.md)
- 完整文档索引：[docs/README.md](docs/README.md)

## 本地构建与验证

使用 JDK 17 与仓库自带 Gradle Wrapper（构建缓存位于 D 盘）：

```powershell
.\gradlew.bat :app:testStandaloneDebugUnitTest :app:assembleStandaloneDebug :app:assembleStandaloneDebugAndroidTest --init-script 'D:\ai-projects\LifeAtlas\tooling\external-build.gradle' --offline --no-daemon
```
