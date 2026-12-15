# Wrist Agent · 腕上助手

[![Platform](https://img.shields.io/badge/Wear%20OS-4%2B%20(API%2033%2B)-0F172A?style=flat-square&logo=wearos)](https://developer.android.com/wear)
[![Material 3](https://img.shields.io/badge/Material%203-Expressive-2563EB?style=flat-square)](#核心交互与视觉架构)
[![Version](https://img.shields.io/badge/Release-4.0.0%20(371)-10B981?style=flat-square)](https://github.com/hkfg1527/wristagent/releases)
[![License](https://img.shields.io/badge/License-MIT-64748B?style=flat-square)](LICENSE)

**独立运行在 Wear OS 圆形智能手表上的原生多模态 AI Agent。**  
由 [花开富贵1527 (hkfg1527)](https://github.com/hkfg1527/wristagent) 维护，面向 `192dp` / `233dp` / `240dp` 圆屏穿戴设备从零构建：不依赖手机伴侣 App 转发，在手腕端独立完成语音识别、深度推理流式输出、多模态识图、风险分级审批与真机工具调用，并提供同网段网页控制台完成精细配置。

---

## 一块独立手表能干什么？

Wrist Agent 不是只会聊天的“表盘 API 转发壳”，而是把完整 Agent 执行回路搬进手表本地：

- **独立语音与图文交互**：按下底栏语音球即可直接说话提问（支持系统语音识别、`Baidu ASR` 及应用内音频采集回退），流式返回结束后按队列/打断策略语音播报；也可从左翼打开输入卡发送文本或压缩附图（`768px` 降采样 / `<= 512KB` JPEG），历史旧图自动剥离控制上下文体积。
- **深度思考与实时流式上屏**：原生解析思维链增量，气泡内动态折叠胶囊展示实时思考计时、内部滚动与自动收起；正文以增量节拍渲染，配合双向平滑追焦镜头保证最新段落始终停留在底栏安全区之上。
- **真机日常事务执行**：可直接让手表帮你设闹钟（`set_alarm`）、起倒计时（`start_timer`，支持 `5分钟` / `1h30m` 等自然时长）、预填新建系统日程（`create_calendar_event`）、查询电量负载（`get_device_status`）、触发线性马达触觉脉冲（`vibrate_device`）、切换极致省电（`set_system_power_mode`）或读取当前时间与实时天气（`query_time_weather`）。
- **实时联网检索与长期记忆**：内置本地网页检索（`web_search`）与 Provider 托管检索开关；通过 `remember_fact` 持久化写入长期偏好（最高 `50` 条），每一条写入均以明文弹窗经你确认后生效，可随时在「记忆」设置中单条审阅或清空。
- **进阶系统执行与自造工具（面向极客与开发者）**：集成 `Shizuku 13.1.5` / `Root` / 本进程受限 Shell 三级后端（`run_shell`），支持让模型在手表端用 `define_tool` 现写带 `$1..$9` 参数模板的可复用命令行工具；专家模式开启「子代理」后还可下发隔离循环任务（`run_subagent`）。
- **标准 MCP 客户端扩展**：支持连接外部 `MCP (HTTP / SSE)` 服务（`mcp_*` 命名空间），支持分页工具发现、自定义请求头、单工具启用与权限策略覆写，让手表成为随身控制节点。
- **免表盘打字的局域网网页控制台**：Watch 端内嵌 `NanoHTTPD` 前台服务（默认 `8080`，端口冲突自动顺延 `8081..8082`），手机或电脑浏览器输入手表 IP 与 4 位访问码即可配置服务商、模型参数、系统提示词、自定义请求头、工具矩阵与 MCP 接入。

---

## 核心交互与视觉架构

### 1. 三键一体与 AGSL SDF 液态双翼
- **单击 / 长按（`340ms`）**：触发或按住语音起录，松手即送入推理；执行与思考态无缝变形为白色「停止」胶囊，一触中断。
- **上滑（`38dp`）**：阻尼跟手进入全功能设置流，支持返回保留列表阅读锚点。
- **横滑（`22dp`）**：以 AGSL 着色器有向距离场（SDF）融球液桥展开左翼（文本 / 图片输入）与右翼（会话 / 模型抽屉）；收回前微幅外弹并由卫星珠回吸归球。
- **三段式阅读让位**：浏览历史时底栏随滚动平缓变淡（`0.55` 透明度），停顿满预设时间（默认 `3 秒`，可调 `1–8 秒`）后收拢成贴边弧条；点按或回到底部即刻复原。

### 2. 风险感知与分级审批工作流
所有工具与命令行调用统一走安全审查引擎，绝不静默放行高危动作：
- **三档安全模式 + 三档审批策略**：提供 `新手 / 标准 / 专家` 三档安全模式，叠加 `全部确认 / 风险确认 / 自动放行` 策略以及单工具独立 `允许 / 询问 / 拒绝` 覆写。
- **高可见风险浮层**：采用「无框暗晕浮动层」保留底层点阵脉动，按风险等级（低 / 中 / 高 / 致命）动态切换强调色、顶部 3 段风险刻度、等宽 `Wear.TextMono` 命令原文槽位及红色「最坏情况」告警。
- **破坏性命令 3 秒强制冷静期**：命中 `dd` 写块设备、`mkfs`、`fastboot`、`rm -rf /data`、停用系统组件等破坏性规则时，滑块拇指强制锁定 `3` 秒倒计时且禁止「记住并放行」。
- **单手滑轨操控**：单击滑轨即拒绝；左滑越过阈值（默认 `85%`，可调 `50%–98%`）才放行并同步塌缩直连执行；可安全复用的命令支持一键「记住并放行」加入归一化白名单。

### 3. 双套设置美学与全端圆屏几何适配
- **99 项设置 / 8 大分区双外观共享数据源**：同一份 `SettingsSpec` 数据驱动 **Material 3 Expressive（M3E 卡片流 + 共享容器转场 + 动态取色）** 与 **终端风格（Terminal 等宽网格 + ASCII 开关）**，涵盖 `连接、MCP、生成、上下文、工具与安全、语音、外观、记忆`。
- **真圆屏弦长与边缘曲线预算**：针对 `192dp`、`233dp`、`240dp` 三档圆屏与表冠滚动专门推导标题行、弧形时钟避让与 `TransformingLazyColumn` 收边曲线，消除圆角裁切文字。
- **纯黑 OLED 节电与微晶点阵**：底色锚定 `#0B0D10`，支持莫奈动态取色、自定义 HEX 主题色及全局动效总开关（关闭后点阵与全部弹性降级直达终态，兼顾续航与无障碍）。

---

## 详细技术规格与可调参数

| 模块 | 参数 / 能力 | 范围 / 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| **运行环境** | Android / Wear OS | `minSdk 33` / `targetSdk 37`（`versionCode 371`） | 独立穿戴应用（`wearable.standalone = true`）；源码构建支持 `-PcompatMinSdk=30` 兼容实验包 |
| **渲染引擎** | Jetpack Compose + Wear M3 | `Compose BOM 2026.02.01` / `Wear M3 1.7.1` | 启用 R8 混淆与资源优化，支持动画总开关降级 |
| **模型协议** | 5 种主流 API 协议 | `OPENAI_CHAT` / `OPENAI_RESPONSES` / `ANTHROPIC_MESSAGES` / `GEMINI_NATIVE` / `AZURE_OPENAI` | 支持自定义模型显示名、真实模型 ID、单模型参数覆写及一键恢复全局 |
| **推理与采样** | 温度 / Top-P / 输出 / 思考等级 | Temperature `0.0–2.0`（`0.7`） · Top-P `0.05–1.0`（`1.0`） · Max Tokens `256–8192`（`2048`） | `ReasoningEffort` 支持 `off / low / medium / high` 及接口自定义原值，Anthropic/Gemini 自动转译思考预算 |
| **流式与网络** | 流式节拍 / 超时 / 重试 / 门控 | 发射间隔 `32ms` · 请求超时 `10–180s`（`40s`） · 重试 `0–3`（`1`） · 退避 `0–5000ms` | 支持仅 Wi-Fi 请求限制、全局自定义 Header（JSON）、独立联网诊断面板 |
| **上下文与记忆** | 历史轮数 / 自动清理 / 长期记忆 | 上下文 `1–200` 轮（`30`） · 会话保留 `不清理 / 7 / 30 / 90 天` · 记忆上限 `50` 条 | 接近模型上下文窗口时支持自动压缩摘要 |
| **多媒体附件** | 图片压缩与剥离 | 最大长边 `768px` · 体积上限 `512KB` JPEG | 自动修正 EXIF 方向，多轮历史旧图自动剥离 |
| **工具与沙箱** | 内置工具 / Shell / 自造工具 / 子代理 | 15+ 项工具 · Shell 超时 `1–120s`（`15s`） · 命令上限 `2000` 字符 · 破坏性冷却 `3s` | 工具输出截断 `500–50000` 字符（默认 `8000`）；子代理读取超时 `15–180s`（`60s`） |
| **审批与交互** | 滑轨阈值 / 自动隐藏 / 表冠增益 | 放行阈值 `50%–98%`（`85%`） · 自动隐藏 `1000–8000ms`（`3000ms`） · 增益 `0.5–3.0x` | 触觉反馈开关 + 振幅档位；支持顶部时钟 `12h / 24h` 制式及硬件快捷键绑定 |
| **网页控制台** | Embedded NanoHTTPD | 默认端口 `8080`（备选 `8081..8082`） · 4 位访问码 · 错误锁定 `1–60` 分钟 | 导出快照自动脱敏 API 密钥、请求头、代理配置与 URL 敏感参数 |

---

## 同类开源 / 商店项目横向对比

目前在 GitHub 与 Google Play 生态中，开源及独立的 Wear OS 大模型应用多集中在“轻量对话壳”或特定生态桥接，数量并不算多（公开主流开源仓库大约在十余个以内），常见代表项目包括：

- **WristAssist**（`DevEmperor/WristAssist`，Java，Apache-2.0）：早期最成熟的 Wear OS 开源 ChatGPT / DALL-E 客户端，主打多线程本地记录、自定义提示词与生图保存。
- **WearAI**（`bugman-007/WearAI`，Kotlin + Compose）：轻量级语音对话助手，主打实时 STT 转文字 + OpenAI 对话 + TTS 语音播报闭环。
- **WatchGPT**（`m0nkeypantz/WatchGPT` / `gaoyu06/WatchGPT`）：面向手表的精简 OpenAI 对话客户端，强调语音球入口、表盘环境模式或轻量 API Key 切换。
- **SpeakGPT**（`AndraxDev/speak-gpt`）：开源多后端聊天客户端，支持多模型/多接口与基础语音交互及无遥测精简变体。
- **ClawWatch**（`ThinkOffApp/ClawWatch`）：偏向多智能体桥接与手表传感器/离线 Vosk 语音的 Agent 实验客户端，连接 OpenClaw 网关同步人体/环境状态。

| 能力维度 | 传统对话壳（WristAssist / WatchGPT） | 轻语音客户端（WearAI / SpeakGPT） | 网关/传感端（ClawWatch） | **Wrist Agent (`v4.0.0`)** |
| :--- | :---: | :---: | :---: | :---: |
| **独立无手机运行** | ✅ | 部分依赖伴侣/外部后端 | 需配合网关 | **✅ 完整独立单机运行** |
| **五大协议多服务商 & 推理参数** | 仅 OpenAI 体系 | 多 OpenAI-compat / Gemini | 依赖网关 | **✅ 5 种原生协议 + 单模型独立覆写** |
| **圆形表盘专属动效与双外观系统** | 基础列表 | 基础 Compose | 定制头像驱动 | **✅ M3E / 终端 99 项同构 + AGSL SDF 双翼** |
| **本机特权 Shell & 自造参数工具** | ❌ | ❌ | 侧重传感上下文 | **✅ Shizuku / Root / `define_tool` 现写工具** |
| **MCP 远端工具 & 专家子代理** | ❌ | ❌ | 网关多 Agent 房间 | **✅ 原生 MCP HTTP/SSE + 隔离 `run_subagent`** |
| **风险分级审批 & 破坏性 3s 冷静期** | ❌ | ❌ | ❌ | **✅ 规则引擎 + 原文透视 + 冷静期滑轨** |
| **局域网网页控制台（配表/脱敏导入）** | ❌（纯表端输入） | ❌ | 网关侧配置 | **✅ 内嵌前台服务（`8080` + PIN 锁）** |

---

## 安装、配对与构建

### 1. 直接安装发行版 APK
前往本仓库的 [**GitHub Releases**](https://github.com/hkfg1527/wristagent/releases) 下载对应版本的官方签名 Release 包：
- **标准版（`Wear OS 4+ / API 33+`）**：下载 `WristAgent-v4.0.0-wear-release.apk`
  ```powershell
  adb install -r WristAgent-v4.0.0-wear-release.apk
  ```
- **首次快速配置**：进入「设置 → 连接」，可直接用手机/电脑打开同一 Wi-Fi 下显示的 `http://<手表IP>:8080` 网页控制台并输入手表上展示的 4 位访问码，一键填写 API Base URL、Key 与常用模型。

### 2. 从源码构建与验证
> 构建环境要求：JDK 17+、Android SDK Platform 37（独立发布包无硬编码密钥）。

```powershell
# 运行全量单元测试（JVM + Robolectric UI 契约）
.\gradlew.bat :wear:testDebugUnitTest --console=plain

# 构建正式签名/优化 Release 包
.\gradlew.bat :wear:assembleRelease

# 可选：为非 Wear OS 4 或 API 30 手表构建实验兼容包
.\gradlew.bat :wear:assembleRelease -PcompatMinSdk=30
```

---

## 隐私与安全声明

- **密钥不出端**：API Key 仅保存在本机 `SharedPreferences`，构建期 `BuildConfig` 不注入任何默认密钥（`allowBackup="false"`）。
- **分享自动脱敏**：通过网页控制台导出配置快照时，系统自动剥离所有密钥、代理设置、自定义请求头及 URL 鉴权参数。
- **高危执行透明可控**：所有设备修改、长期记忆写入及命令行调用均可随时通过单击滑轨拒绝。

---

- **开发者**：[花开富贵1527 (hkfg1527)](https://github.com/hkfg1527)
- **开源协议**：[MIT License](LICENSE)
