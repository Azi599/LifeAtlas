# 构建与验收工具

从项目根目录调用。先读参数与外部依赖；本次未运行安装 App、占用模拟器或清数据的脚本。退出成功不等于完整产品验收通过。

## 构建、素材及工作流

| 工具 | 范围及副作用 |
| --- | --- |
| `verify_wrapper.sh` | 调用 Wrapper 并重试，可能下载 Gradle，不是静态校验 |
| `prepare_emulator.sh` | 准备系统镜像，可能安装 SDK 组件 |
| `android_verify.sh` | CI Android 测试和截图，会操作设备 |
| `screenshots.py`、`screenshots.sh` | 截图采集，会安装/启动 App 和改变测试状态 |
| `package_icons.py` | 从原始素材生成图标，先检查路径 |
| `forge_job.py` | 源码生成和 GitHub 构建任务，涉及联网和外部写入，按任务授权使用 |

## Android 验收入口

| 工具 | 默认行为和依赖 |
| --- | --- |
| `v21_acceptance_rerun.ps1` | `-Mode Merged` 跑当前 JVM 门禁；指定 `-Serial` 和 `-RunAndroidTest` 才跑仪器测试。`Repro` 必须显式提供外部 `-BaselineApk`，工作区不保留旧包 |
| `verify_cross_entry_acceptance.py` | 必须指定 `--apk`；默认只读核验元数据/签名；`--run --serial` 才跑跨入口链路，依赖工程外驱动与输入法 |
| `run_wide_input_acceptance.py` | 必须指定 `--apk`；默认只读核验；`--run` 会重置测试状态并调用 AI，`--install` 安装包，依赖外部驱动、用例及代理 |

示例（先替换占位符）：

```powershell
.\scripts\v21_acceptance_rerun.ps1 -Mode Merged
python scripts/verify_cross_entry_acceptance.py --apk '<当前候选 APK 绝对路径>'
python scripts/verify_cross_entry_acceptance.py --apk '<当前候选 APK 绝对路径>' --run --serial '<空闲隔离设备>' --out build/cross-entry-acceptance
.\scripts\v21_acceptance_rerun.ps1 -Mode Merged -Serial '<空闲隔离设备>' -RunAndroidTest
```

无设备或未加仪器测试参数时可能只完成 JVM 层，报告必须记录跳过。历史默认 JDK/SDK/ADB 路径需核实或通过参数覆盖；构建前固定既有 `ANDROID_USER_HOME` 保持签名一致。旧复现测试的版本号不代表当前发布版本。

## Python 辅助逻辑验证

`test_attachment_logic.py`、`verify_attachment_integration.py`、`verify_analysis_flow.py`、`verify_natural_input_fixes.py`、`verify_lifeatlas_e2e_evidence.py` 含 Python 模拟、合成 SQLite 或源码层检查。名字里的 integration/e2e/evidence 不代表真实 Android 验收，只能证明脚本自身逻辑。

持久化、Compose 渲染、系统相机回调、图文落库、跨页对账和撤销仍须通过 Kotlin/Android 入口验证。新增回归复用现有真实链路，不堆叠 Python 业务副本。
