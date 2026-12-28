# 参与 KRONO

[回到使用说明](README.md) · [报告问题或提建议](https://github.com/hkfg1527/KRONO/issues/new/choose) · [查看 CI](.github/workflows/android.yml)

较大的功能或交互调整请先开 Issue 说明使用场景。报告问题时给出设备、系统 API、应用版本、操作步骤、预期和实际结果。日志只保留必要的错误行，移除密钥、地址、访问码、设备标识和对话内容。

## Android 11

目标是在允许安装 Android 应用的普通安卓手表上完成首次启动、文字对话和设置操作。优先验证 API 30、无 Google Wear 共享库、192dp 圆屏、无 Root 的环境。OPPO 具体机型和固件尚未实测。

1. 在 GitHub [创建 Fork](https://github.com/hkfg1527/KRONO/fork) 时取消只复制默认分支的选项。从 `compat/android-11` 新建工作分支。已有 Fork 也可从上游同步该分支。
2. **第一项任务** 运行现有 [Android 11 Robolectric 测试](wear/src/testAndroid11/java/com/example/myapplication/presentation)：它们覆盖 API 30 首次引导、无系统语音服务时的文字输入与返回，以及圆屏/矩形屏时钟、触觉降级和通知开关。无需真实模型密钥。遇到尚未覆盖的可复现问题时，再补对应回归测试并修复首个阻塞点。
3. 提交 PR 时选择上游 `hkfg1527/KRONO` 的 **`compat/android-11`** 作为 base。在 Checks 看默认包和兼容包结果。首次贡献可能需维护者批准运行。无需上传安装包、密钥或设备标识。
4. 有真表时记录型号、固件、API、ABI 和最小复现步骤。分别核对冷启动、软键盘避让、返回手势、通知开关和无系统时钟时的提示。只使用维护者验签的正式包，保留已有数据。

| 入口 | 当前状态 |
| --- | --- |
| [模块配置](wear/build.gradle.kts) 和 [清单](wear/src/main/AndroidManifest.xml) | `-PcompatMinSdk=30` 放宽手表特征与 Wear 共享库要求；默认与兼容包均已移除未使用的 `play-services-wearable`、放开 `microphone` 必需特征并补充 Shizuku `<queries>`。两种构建使用相同应用 ID。 |
| [清单测试](wear/src/test/java/com/example/myapplication/WatchManifestTest.kt) | 检查合并后的清单，防止依赖重新引入 Wear 必需条件或未使用 GMS 组件。 |
| [非 Wear OS 冒烟与形态测试](wear/src/testAndroid11/java/com/example/myapplication/presentation) | API 30 测试覆盖圆屏首次引导→文字输入→返回、方/矩形屏时钟与进设置页，以及触觉 primitive 不可用降级。 |
| [通知开关](wear/src/main/java/com/example/myapplication/presentation/ui/settings/BackgroundTaskPermission.kt) | API 30 测试覆盖系统通知开关与不可用时的提示；设置项已接入后台任务设置。 |

默认单测命令见下文。API 30 测试使用 `:wear:testDebugUnitTest -PcompatMinSdk=30 --console=plain`；检查 API 30 Release Kotlin 编译时另运行 `:wear:compileReleaseKotlin -PcompatMinSdk=30 --console=plain`。CI 在临时签名配置仍有效时执行这项 Release 编译。若本地还要复现 CI 的 Release APK 签名检查，需准备完整的 `keystore.properties` 和存在的 keystore。去掉属性再验证默认包。若使用 Robolectric 离线依赖目录，需要准备测试使用的 API 30、34 和 35 依赖。CI 不保存或使用维护者发布证书；它先验证缺少配置时 Release 被拒绝，再生成临时 CI 证书签名并核对 APK，兼容分支的 Release 编译也在该临时证书作用域内执行。

## 从哪里读源码

项目只有一个应用模块 [wear](wear)。应用 ID 为 `dev.ghr.wristagent`，Kotlin 命名空间为 `com.example.myapplication`。不要按应用 ID 推断源码包路径。

| 关注点 | 入口 | 检查重点 |
| --- | --- | --- |
| 对话与流式响应 | [ChatViewModel](wear/src/main/java/com/example/myapplication/presentation/ChatViewModel.kt) → [AgentDispatcher](wear/src/main/java/com/example/myapplication/agent/AgentDispatcher.kt) | 停止、异常、审批和会话切换 |
| 工具与权限 | [AgentToolRegistry](wear/src/main/java/com/example/myapplication/agent/AgentToolRegistry.kt) · [特权执行](wear/src/main/java/com/example/myapplication/agent/privilege) · [MCP](wear/src/main/java/com/example/myapplication/agent/mcp) | 工具声明、参数校验、拒绝时无副作用、超时与结果边界 |
| 圆屏与设置 | [界面](wear/src/main/java/com/example/myapplication/presentation/ui) · [设置](wear/src/main/java/com/example/myapplication/presentation/ui/settings) · [资源](wear/src/main/res) | 两种外观、中英文、持久化、最小圆屏和表冠 |
| 网页控制台 | [服务端](wear/src/main/java/com/example/myapplication/agent/remote) · [前端](wear/src/main/assets/console) | 字段一致性、鉴权和脱敏导出 |
| 构建与验证 | [模块配置](wear/build.gradle.kts) · [依赖版本](gradle/libs.versions.toml) · [单元测试](wear/src/test/java/com/example/myapplication) | 版本、权限、依赖大小和回归范围 |

## 构建和测试

公开仓库新克隆需准备 JDK 17、Android SDK Platform 37、相应 Build Tools 和可用的依赖下载环境。设置 SDK 路径后在根目录使用 Gradle Wrapper。Windows 下的入口为 `.\gradlew.bat`，Linux 或 macOS 可用 `sh ./gradlew`。共用工作区请沿用已有的串行构建入口。

| 任务 | Gradle 参数 |
| --- | --- |
| 指定测试 | `:wear:testDebugUnitTest --tests "*.SettingsSpecTest" --console=plain` |
| 全量 JVM 和 Robolectric 测试 | `:wear:testDebugUnitTest --console=plain` |
| 验证优化构建 | `:wear:assembleRelease --console=plain` |

先完成指定用例，再跑相关守卫和全量测试。HTML 报告在 `wear/build/reports/tests/testDebugUnitTest/index.html`，XML 在 `wear/build/test-results/testDebugUnitTest/`。按类筛选后报告可能只含选中的用例。Android CI 运行单元测试，真机兼容性和正式签名要另外验证。

**签名注意事项**　Release 构建要求完整的 `keystore.properties`（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`）及存在的 keystore；缺少任一项时 Release 任务会失败，不会回落到 Debug 证书。CI 用短期临时证书验证签名路径，不代表官方发布签名。验证官方安装包请按 [README](README.md#首次使用) 核对对应发布文件。不要为解决证书冲突删除手表上的数据。

## 提交前检查

1. 业务缺陷先用公共接口重现，明确期望值和实际值。覆盖正常与边界输入，用最小改动修复。保留原有守卫及断言强度。
2. 新增工具要同时检查模型是否可见、执行时权限、拒绝路径、错误回执和子代理行为。界面改动检查 192dp 紧凑圆屏及常规圆屏，标明哪些是模拟器结果。
3. 说明测试范围、失败、跳过和未验证项。用户可见的变化写入 [更新日志](CHANGELOG.md) 的「未发布」，保留已发布记录。
4. 只提交相关源码、资源、测试和公开说明。排除本地工作笔记、开发脚本、签名材料、设备输出、截图和安装包。提交前检查暂存区差异。
5. 使用 Conventional Commits，如 `fix(wear): preserve pending approval on reconnect`。提交标题解释意图，不使用表情符号。

贡献按 [MIT](LICENSE) 授权。
