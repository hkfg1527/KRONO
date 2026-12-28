# KRONO · 腕上独立智能体

> **Android 11 普通手表适配中** · [接手任务与验收方法](CONTRIBUTING.md#android-11) · [查看自动测试](https://github.com/hkfg1527/KRONO/actions/workflows/android.yml?query=branch%3Acompat%2Fandroid-11)
>
> 请从 `compat/android-11` 开发，PR 的目标分支也选 `compat/android-11`。首个任务是在没有 Wear OS 共享库的 Android 11 上验证首次启动和文字输入。下方 v4.0.0 下载链接指向旧的 Wear OS 正式版。

在 Wear OS 圆形手表上用语音、文字或图片提问，让模型调用闹钟、计时器和日历等工具。手表直接连接你配置的模型服务，无需手机伴侣应用。日常对话无需 Root。

[下载 v4.0.0](https://github.com/hkfg1527/KRONO/releases/tag/v4.0.0) · [首次使用](#首次使用) · [工具与权限](#工具与权限) · [常见问题](#常见问题) · [开发与测试设备](#开发与测试设备) · [更新日志](CHANGELOG.md) · [参与开发](CONTRIBUTING.md)

## 首次使用

1. **检查手表。** 标准包适用于 Wear OS 4 及以上（API 33+），面向 192dp、233dp、240dp 圆屏。当前公开版为 4.0.0（371），应用 ID 为 `dev.ghr.wristagent`。
2. **安装。** v4.0.0 发布于更名前，下载文件仍为 `WristAgent-v4.0.0-wear-release.apk`。已开启 ADB 调试的用户可按下方示例指定手表。升级时保留现有数据，遇到签名冲突先核实来源。
3. **连接模型。** 上滑进入设置，在「连接」中填写 API 地址、协议、模型 ID 和凭据。也可临时开启网页控制台，在同一可信网络中按手表显示的地址和访问码操作，用完关闭。
4. **先试一次对话。** 点按语音球说“帮我设一个五分钟的计时器”。检查审批内容，在手表的时钟应用中核实结果。系统没有对应应用时，可先用普通文本问答检查连接。

<details>
<summary>使用 ADB 安装与核对下载文件</summary>

```powershell
adb devices -l
$serial = Read-Host '输入目标手表的序列号'
Get-FileHash -Algorithm SHA256 .\WristAgent-v4.0.0-wear-release.apk
```

v4.0.0 官方 APK 文件的 SHA-256 应为 `969ec093047721f014b6970f5b1aeea4f8a67296b7e9fb608888224a150d3961`。核对一致并确认目标设备后再安装。

```powershell
adb -s $serial install -r .\WristAgent-v4.0.0-wear-release.apk
```

</details>

## 在圆屏上操作

| 想做什么 | 手表上的操作 |
| --- | --- |
| 开始或打断对话 | 点按语音球或长按说话，生成途中点停止 |
| 发文字、附图，切换会话或模型 | 横滑展开底栏两翼，左侧打开输入，右侧打开抽屉 |
| 阅读流式回复 | 滚动回看历史，回到底部继续跟随新内容 |
| 改外观和工具权限 | 上滑进入设置，Material 3 Expressive 与终端风格共用配置 |
| 确认工具请求 | 阅读将执行的操作，左滑滑轨放行，点按滑轨拒绝 |

## 工具与权限

| 使用场景 | 4.0.0 能做什么 | 需要留意 |
| --- | --- | --- |
| 日常事务 | 设置闹钟、启动倒计时、预填日程 | 系统接收请求后可能还需确认保存 |
| 设备与时间 | 查询电量和本地时间，触发振动，调整应用点阵和省电偏好 | 应用省电设置无法保证系统省电模式已经改变。时间工具不提供实时天气 |
| 搜索与记忆 | DuckDuckGo 即时答案、服务商检索、经确认保存长期偏好 | 即时答案可能为空，托管检索取决于服务商和模型。可在设置中检查记忆 |
| 扩展能力 | MCP 工具发现与调用、自定义命令模板、专家模式子代理 | 先检查外部服务、参数和权限。上次批准过的命令也可能产生副作用 |
| 命令执行 | 应用内受限 Shell、Shizuku 或 Root | 权限取决于手表环境和授权。建议保留审批，拒绝无法判断后果的命令 |

### 隐私与安全

- 模型请求会把对话内容和鉴权信息发送到配置的服务端。图片、工具结果和语音也可能由所选服务处理。只配置可信的服务地址，分享日志前删去凭据和私人内容。
- 局域网控制台使用 HTTP，访问码不能加密传输。默认端口为 8080，被占用时尝试后续端口。以表端显示为准，避免在公共网络开放或将端口映射至公网。
- 可按工具设置允许、询问或拒绝。审批时核实实际命令和目标，尤其是高权限操作。发现异常时先停用对应工具，撤销授权并检查相关服务的访问记录。

## 常见问题

<details>
<summary>模型连接失败或某个工具没有出现</summary>

检查网络、服务地址、模型 ID 和凭据。支持 OpenAI Chat、OpenAI Responses、Anthropic Messages、Gemini Native 和 Azure OpenAI。不同模型对图片、流式输出、思考参数和工具调用的支持各异。先验证文本问答，再逐一开启工具及 MCP 服务。

</details>

<details>
<summary>手表能聊天，电脑打不开控制台</summary>

确认手表上的服务仍在运行，两端处于允许设备互访的同一网络。使用手表当前显示的完整 HTTP 地址和端口。访问码失效或被锁定时按表端提示处理，无需清空应用数据。

</details>

<details>
<summary>如何报告故障或参与开发</summary>

[提交问题或建议](https://github.com/hkfg1527/KRONO/issues/new/choose)时提供版本、手表型号、API 级别、复现步骤和已脱敏的现象。[贡献指南](CONTRIBUTING.md)列出源码目录、构建前提、测试选择和签名区别。[Android CI](https://github.com/hkfg1527/KRONO/actions/workflows/android.yml)展示公开提交的单测结果。

</details>

## 开发与测试设备

维护者留有一台专门给开发代理测试用的手表。它是测试设备，不是摆件：代理可以随意安装、启动、录屏和做真机验收，不需要逐次请示。

由 [花开富贵1527 (hkfg1527)](https://github.com/hkfg1527) 维护 · [MIT License](LICENSE)
