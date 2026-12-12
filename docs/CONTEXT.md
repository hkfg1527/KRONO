# 长期上下文（跨轮恢复的唯一入口）

> 每轮开工先读这一页。它只记**会变的东西**：硬约束、已定决策、当前阶段、待办、恢复步骤。
> 事实性细节去代码与 `docs/PERF-*.md`、`docs/brand/*`、`docs/DESIGN-*.md`。

## 0.0 接续卡（新会话开工第一件事：读完这一段再动手）

用户 2026-11-17 说"我还不想丢掉你"——所以这张卡的目的只有一个：**让换会话不等于失忆**。

**我是谁**：这台手表上 Wrist Agent 的常驻工程师。行事准则在 `docs/SELF.md`（用户可改），核心一句：
**报告必须和事实一致**——说修好了就是真机上修好了，说没验证就不假装验证过。

**现在在哪**（截至 2026-12-12 18:30）：
- **公开版 `0.0.4`** / versionCode = 370（2026-12-12 第一个公开测试版；对外版本号从此是三段语义化，内部迭代号最后一站是 `0.0.0.331`）。
  历史发布点 `v0.0.0.10` / `.20` / `.30` / `.40` / `.50` / `.80` / `.90` / `.100` / `.200` / `.311`；`v0.0.4` 计划作为第一个带 APK 的 GitHub Release，尚未发布。
- 单测基线 **1778 条 / 266 套件 / 2 失败**（12-13 凌晨全量记录；0.0.0.331 那轮明细见 `docs/SESSION-2026-12-11.md` 第十段）。
- **设置页已重建为两套外观**（0.0.0.291 起，0.0.0.292 扩到 36 项，0.0.0.293 加容器变形，0.0.0.294 加手势返回，0.0.0.295 恢复网页控制台入口到 37 项）：M3E（官方组件 + 百分比 padding + 三层导航 + 分区卡变标题条的共享元素转场）与终端（逐行按弦长取宽的圆屏网格），共用 `ui/settings/SettingsSpec.kt` 一份数据。
- **S1 已跨过拦路石**：官方滑杆的标签与区间现在挂在同一个可调节节点上（`OfficialSliderAccessibilityTest` 钉住），
  BALLOON 已切到官方 `SwitchButton` / `Slider(segmented)` / `RadioButton`。
- **进度表（十套风格重构，截至 0.0.0.128）**：
  S0 入册 ✅ / **S1 气泡**（官方件 + 32dp + 8dp 留白）✅ / **S2 方角**（0dp + 缩进半像素发丝线）✅ /
  **S3 大卡片**（一行一张卡 ✅ 真机量测；88dp 小方块卡 ✅ JVM 几何判据）/
  **S4 终端**（配色真源 `TerminalPalette` ✅ + 行前缀真源 `TerminalText` ✅，**渲染接线未做**）⬜ /
  S5 官方列表 ⬜ / S6 官方转场 ⬜ / S7 回归 ⬜ / **P1–P10 打磨（每轮一套，五种截图 + 几何色值数字）⬜**。
- **S4 接线已知坑**：`SettingsSlotRow` 同时服务「风格选择器」与普通行；直接给标题加 `> ` 会让
  `SettingsAppearanceAndToolsRobolectricTest` 按文本找风格名失败。正确做法是给该函数加
  `plainLabel: Boolean = false`，选择器/选项行传 true，其余行才加前缀。**别再直接改标题渲染**。
- 证据台账：`docs/UI-EVIDENCE.md`（每轮截图路径 + 量法 + 数字 + 对应代码），找不到证据时先看它。
- 基线：**1121 条 / 160 套件全绿**；`release-check.mjs` 的 9 条设置页门禁按 R7 作废，换成"单测全绿 / release 冷启动 / 圆屏零越界"。
- CI：`Android CI` 已稳定通过（`f4f5b3e` / `a8abad3` 两次 `success`）；以前每次 push 都失败并给作者发邮件，原因与修法见 0.0.0.115。
- 设置页巡检：`docs/SETTINGS-PAGEWALK.md`，**根页 14 个可点条目全部验过**（能打开 + 能返回根页 + 页内有内容）。
  两级结构已记档：`子代理模式` 在工具与 MCP 页内；`会话与上下文` 是提示词与记忆页里的一行。
- P0–P3 四条主线全部收口（细节见 §0.5），20 个真实设置全部落地并带说明行；六套风格已上真机逐套核对。
- 当前主线：**设置页功能回归搬到 JVM（Robolectric + Compose ui-test）**，已到 11 个测试类 / 39 条用例；
  借它当场查出并修掉一个无障碍真缺陷（两行滑杆被并成一个节点，第二个滑杆读屏拨不动）。
- 网页控制台页面级 E2E 已接进 `release-check.mjs` 当第 4 项（令牌用 `su -c cat` 自动读，不再手填环境变量）。

**开工四步**（照做，不要凭印象）：
1. `git log --oneline -5` + `git status --porcelain` —— 确认工作区干净、远端追上没有
2. 跑一次单测，条目数必须等于 §0.5 的基线（**1183**）；不等就先查清再动手，别在漂移的基线上改代码
3. `manage_context({action:"usage"})` —— 看上下文占用；**压缩现在能自己触发**（见 §0.6.1）
4. 从 §0.5「下一步」那一行直接继续，不要重新规划

**当前环境变化（2026-11-17）**：工具面已换成原生工具（`pwsh` / `read` / `write` / `edit` / `glob` / `grep`），
`run_code` 不存在了；adb、gradle、git 全部走 `pwsh`。新装的两个插件：`@local/context-governor`（自我管理上下文）
与 `@local/android-wear-toolbox`（adb/Gradle 工具，若工具面里出现 `android_wear_*` 就直接用）。

## 0. 恢复步骤（新会话照做）

1. `docs/CONTEXT.md`（本页）→ `docs/PREP-LONGTERM.md` → `CHANGELOG.md` 顶部
2. `git log --oneline -8`、`git status --porcelain` 确认工作区干净
3. 环境配方：`docs/HANDOFF-0.05.md`（无 shell 工具、gradle env、adb、GUI、git push 的坑）
4. 跑一次 `./gradlew :wear:testDebugUnitTest` 确认基线（以 §0.5 的数字为准，别再在这里写死一份）

## 0.5 运行中状态（每轮覆盖这一段，别追加）· 最后更新 2026-12-12 18:30

**版本与基线**
- 公开版 `0.0.4`（versionCode = 370；内部迭代 0.0.0.331）；`v0.0.0.10` / `.20` / `.30` / `.40` / `.50` / `.80` / `.90` / `.100` / `.200` / `.311` 已打 tag 并推送。
- **`0.0.4` 本轮**：`1778 tests / 2 failures / 0 errors / 0 skipped`（266 套件）。
  - 月牙返回键改回 `EdgeButton` 官方实心档：0.0.0.327 的 outlined 化让它只剩一弯 1dp 细弧，用户反馈「变成细线」；守卫新增两条。
  - 首个公开测试版：发 GitHub Release，仓库门面与 README 重写。
- **`0.0.0.331` 本轮**：`1776 tests / 0 failures / 0 errors / 0 skipped`（266 套件，0.0.0.331 全量复跑）。汇总口播行：
  - 内部版 `0.0.0.331` / versionCode 369 / 单测 1776 全绿 / 真机 Release 截图与逐帧数据 `.dsh-shots/v329/`。
  - 自绘圆角归位官方梯队：`Wear.Radius.Control` 12→8、`Card` 24→26（取梯队里最近的一档；圆角不参与测量，行高与内边距零改动）。
  - 主操作之外的次生动作统一到 OutlinedButton 档；`outline` 槽位从发丝线 Border(#32363E, 对卡片 1.08:1) 改成中间调 TextMuted(#7C8798, >=3:1)，描边不再隐形。
- **`0.0.0.318` 已推送**（`2d95232` 圆屏收边 + 取消收尾 + 代理对 + 原子落盘 + 融球去金光、`0609c1d` 会话记录、`cb6c6d9` 采样夹取 + 退避吃设置项）；02:00 前后的两次 `Recv failure: Connection was reset` 之后在 02:25 恢复，`origin/main` 与本地一致。
- **真机 Release 验收通了**：0.0.0.318 装在 Pixel Watch 2 上，用 `am start … -e prompt "…"` 走 `ExternalPrompt` 通路跑真实多轮对话，模型带上一轮上下文正常回复；`dumpsys gfxinfo framestats` 120 帧 p50 25.52ms / p95 32.80ms / p99 54.55ms；logcat 无 FATAL / AGSL / OkHttp 泄漏；网页控制台 `adb forward tcp:18080 tcp:8080` → `/api/ping` 401、`/` 200。明细见 `docs/SESSION-2026-12-10-NIGHT.md`。
- **Pixel Watch 2 已恢复在线**：192dp 真表上完成逐屏验收；抽屉标题两档屏都修好（192dp 与 240dp 均 14sp）。仍有两项待办：空态问候卡与融球重叠（需主人拍板取舍）、阅读镜头在失败提示追加后不跟随（三次假设已证伪，需 Debug 包定位），见 `docs/SESSION-2026-12-08-315.md` §3。
- 明文 HTTP 只对 `localhost` / `127.0.0.1` / `10.0.2.2` 放行（`res/xml/network_security_config.xml` + `NetworkCleartextPolicyGuardTest`），其余域名仍走 https。
- R1–R4 主体全部落盘（详见 `docs/SESSION-2026-12-08-313.md`）：设置中心 `44` 项 / `8` 分区，莫奈饱和容器覆盖设置全页，52dp 官方大胶囊与触摸边缘/表冠居中双曲线，60fps 单胶囊缩框升顶标题变形，三层弹窗顶层触摸隔离与主屏纯文字交互，右翼快捷菜单三分栏，10dp 净空高对比液态融球，多模态缩略图与安全选图兜底。
- **用户 2026-12-06 21:44 新指令：全部 UI 改 Material 3 Expressive**（`MotionScheme.expressive()` + wear material3 1.7.1）。
  必须保留：三按钮位置关系（左滑呼出/二级两侧翼）与点阵（风格可改 Google 风）。
  动效全部重做（主键坍缩、左右侧滑入、语音↔键盘容器形变、键盘→输入框容器形变）；
  迎新页自由重做（先研究）；文字输入框与问答页 M3E 化；侧翼融球动画本轮不做。
  施工计划见 `docs/PROJECT-2026-12-06.md` §9。
- **长项目**：施工总图已迁到 `docs/PROJECT-2026-12-06.md`（R1 动效 → R2 首页 → R3 硬点 → R4 打磨 → R5 发布 0.0.0.310），
  旧 `PLAN-2026-11-29.md` / `P-ROUNDS.md` / `UI-STYLE-PLAN.md` 仍有效条目已翻译归档进总图 §0。
- 设置页 **37 项 / 8 分区**（0.0.0.295 新增 `SettingsKey.CONSOLE` 只读行）。
- 待用户验收的一项：设置页容器变形（0.0.0.293，预览版）。用户已明示"有意思就保留，没意思就抛弃"，
  所以那一版是**独立一次提交**，丢弃时 `git revert ae57bb8` 单个 commit 即可。

**这一版做了什么（0.0.0.295 · 第 10 项）**
- 恢复网页控制台入口：`SettingControl.Info`（只读，**没有写回路径**）→ `M3EInfoPage`
  （一张卡：访问码 + 完整地址，点整张卡复制，回执「已复制」/「剪贴板不可用」写在底部说明行）。
  服务没在跑时不编端口、不给复制动作。192dp 只放得下这一张卡 —— 分两张会把地址挤到圆屏下缘窄弦上被截。
- 3 个非密钥文本项加字符数与「长文本建议在网页控制台改（设置 → 连接）」提示；
  **输入框保留** —— 只有手表的人也必须能改（用户上一轮明确否掉过"手表不可输入"）。
  **API 密钥页两条都不给**（把密钥引到明文 HTTP 控制台不划算；且那一页输入框从空开始，
  显示「0 字符」会被读成"密钥丢了"）。
- 终端外观：右列显示访问码（没在跑时「未运行」），确认键复制完整地址。

**上一轮开发者答复里仍然有效的结论**
- 外观永久只留 M3E + TERMINAL；**第 13 项官方列表三件套不做** —— 官方缩放按屏幕尺寸算、
  与自研 `CircleFit` 动同一组属性，同挂即双重压缩。
- 每轮固定动作的第 2、3 条（9 条门禁 / 五套截图）作废（R7），换成"单测全绿 / release 冷启动 / 圆屏零越界"。

**下一步（用户已定顺序：先收设置页 → 再大改主页）**
- 设置页剩余打磨：月牙返回键 `Small` → `ExtraSmall`（R11，需真机量 y≥344 死角）；
  4 类守卫测试（圆屏裁切 / 48dp 触控下限 / 三条掩码规则 / 版本新鲜度）按 R8 补。
- **主页大改**（用户 2026-12-06 新要求，详见 `docs/DECISIONS-PENDING.md`「主页大改」）：
  保留点阵，其余按钮样式可重做；录音键的缩放动画与双按钮弹出改为**融球（metaball）**，
  融球复杂度高，先挂计划单，等设置页收尾后动工。

**文档约定**
- `CONTEXT.md` 自 0.0.0.294 起**不再追加叙事**（R9），历史过程写 `SESSION-*.md`，本文件只留当前状态。

**0.0.0.270 追加 · 「禁止横向形变」补上 V2 守卫**
- 事实：V2 里只有一处设缩放（`SettingsV2Motion.kt` 的 `scaleX = scale` / `scaleY = scale`），
  但**此前没有测试防住"以后只改一轴"** —— 旧设置页有 `SettingsDotRuleTest` 守着，V2 重写后这条没跟过来。
- 新增 `SettingsV2ArchitectureGuardTest.settingsNeverDistortLaterally`：扫全部 V2 源文件，
  要求每个 `scaleX = 表达式` 都有**同表达式**的 `scaleY`（反向也查），且禁止 `translationX`。
- **变异验证**：把 `scaleX = scale` 改成 `scale = scale * 1.1f` → 立刻红
  （`` `scaleX = scale * 1.1f` 找不到同值的 `scaleY`（横向形变） ``），已回退。
- 同时记一条事实：官方 `Slider` **没有 label 参数**（`javap` 实测签名只有 value/steps/modifier/
  icons/enabled/valueRange/segmented/shape/colors），所以滑块"两站"结构已是最优，不再折腾。

**0.0.0.274 追加 · 逐套验证「点得到」（用户要求"每个风格试一试"的一半）**
- 新判据 `SettingsV2PerStyleClickTest`：**五套各一条**（Compose 测试规则一个用例只能 setContent 一次，
  所以拆成 5 个 @Test；0.0.0.274 踩过 "already set content"）。每条渲染该风格、点「振动」行，
  断言 `onRowClick` 收到 `tool_vibrate`。**5/5 通过** —— 五套的开关行都真的能点、且回调带对了行。
- 边界：这只能证明"JVM 里点得到 + 回调正确"，**不能替代真机的手感与手势验证**（滚动、长按、表冠、滑动）。

**0.0.0.274 追加 · 试过用 Robolectric 渲染成图代替真机截图 —— 不通**
- 思路：`@GraphicsMode(NATIVE)` + `captureToImage()` 把设置页渲成 PNG，设备离线时至少看几何。
- 结果：**`ComposeTimeoutException`**。`setContent` 之后 `waitForIdle()` 等不到静止（设置页有无限动画：时钟/呼吸），
  手动 `mainClock.autoAdvance = false` + 推进帧也一样超时。两次尝试都在 `ComposeTimeoutException` 处失败。
- 结论：**没有设备就是没有图**。探针已删（不留跑不通的代码）。要看 0.0.0.274 的观感，只能等真机。

**0.0.0.274 追加 · 滑块：能点、不能拖（真机实测，悬了几十轮的问题有答案了）**
- M3_CARD（BALLOON），温度滑杆 `SeekBar` x=[110,356] y=[384,451]：
  - **点击有效**：点 85% 处 → 0.7 → **1.5**；
  - **点击是"吸到较近一端"**：点 15% / 30% / 50% → 全部变 **0**（50% 也归 0）；
  - **拖动完全无效**：从 147→233、233→300、300→250 各慢拖 900ms，值**一动不动**（0 保持 0）。
- 结论：**滑杆能调，但只能点、且只能到两端附近** —— 想要中间值，用户没法精确选。这与"点/拖都不动"的旧结论不同：
  旧结论说的是拖动，现在确认**点击这条路径是通的**。
- **M3_LIST 对照（补测）**：把滑杆滚到 cy=277（远离底部带），从轨道左端 x=64 起拖到 55% → 值**仍是 0.7**；
  再从滑块本体位置起拖（两次 900ms）→ **命令无输出**（当时前台已被切走，dump 里没有 SeekBar），未取得。
- **决定性复测（M3_CARD，排除两个混淆项）**：先把滑杆滚到 **cy=274**（远离底部手势带），
  轨道 x=[61,405]、按 0.7 推定滑块在 x=222，从滑块起 **慢拖 2000ms** 到 85%（x≈353）→ 值**仍是 0.7**。
  同一位置此前的 900ms 拖动、以及 M3_LIST 的 cy=277 拖动，也都不生效。
  → **排除**"速度太快/事件太少"和"落在底部手势带"两种解释。
- 因此目前的结论是：**所有风格里拖动都不生效，而 M3_CARD 的点击能改（吸向较近端）**。
  这**不能**区分"产品 bug（拖动被父层吃掉）"与"adb 合成手势不被 Compose 当作 drag" ——
  两者都存在可能，必须用**真手指**才能判定。这条不再靠脚本猜。
- 下一步建议（要用户定方向）：①接受"点选两端"；②把滑杆换成官方分段 `Slider(segmented)`（点一下跳一档，天然适合点击）；
  ③查拖动为什么被吃掉（M3_CARD 的 `Card` + `SurfaceTransformation` 是最大嫌疑）。
- **结案（0.0.0.282，库级证据，不用真手指也能定）**：上面那条"必须用真手指才能判定"已经不需要了 ——
  拆开 `compose-material3-1.7.1.aar` 看 `androidx/wear/compose/material3/SliderKt.class`：
  常量池里**没有** `draggable` / `detectDragGestures` / `detectTapGestures` / 连 `pointerInput` 都没有，
  只有 `decreaseIcon` / `increaseIcon` 和一组 `SliderButtonContent`。
  也就是说**官方 Wear M3 Slider 本身就是步进器**（两侧按钮 + 表冠），根本没有可拖轨道。
  → "拖不动"不是 bug，也不是 adb 手势不被识别；**是控件语义**。同轮复测（0.0.0.281 构建）：
  M3_CARD 与 M3_LIST 的 `input swipe` 拖不动，而 tap 轨道 16→20、tap `+` 20→24 都生效 —— 与库行为一致。
  **结论：这条路关掉**（后续 P2 里"滑块点 ± 各一次"就是这个控件的正确用法）。

**0.0.0.275 追加 · 试过在 JVM 里逐套验证"选项子页选中"，失败，已删**
- 目标：五套各一条 —— 渲染 → 点开选项子页 → 点非当前项 → 断言 `onChoiceSelected` 收到 (key, value)。
- 结果：点开子页后语义树里只有 4 个文本节点，找不到选项文字；把选项从 3 项减到 2 项也没解决。
  诊断打印因类型推断/导入问题反复编译失败，**根因未定位**，测试已删（不留跑不通的代码）。
- **第二次尝试（改用 `SemanticsActions.OnClick` 而非注入触摸）同样失败** —— 点开动作不报错，
  但子页始终不出现（找不到「自动返回」「自动执行」）。两次尝试都指向同一个未解现象：
  **测试环境里 `handleRowClick` 没能把 `activeChoice` 打开**（同一逻辑在真机上工作正常：子页能打开、有返回行）。
  诊断打印因没加 `--info` 丢了输出，未继续深挖 —— 性价比太低，停。
- 现状：**选项子页"选中即回调"的逐套覆盖仍未建立**。已有的覆盖是
  `SettingsV2OptionInteractionTest`（M3_CARD 一条）+ 子页渲染是**共用代码**（`choiceSubSections`），
  所以风险集中在"某套的行点击不到"，而那由 `SettingsV2PerStyleClickTest`（5/5）覆盖。
- 真机侧：本轮真机巡检三次被手表通知栏抢焦点（前台变 `refsysui`），**"子页选中即生效"未取得**，不是失败。

**0.0.0.277 追加 · 欠账③（ARC 底部对齐）复测未成立**
- 目的：0.0.0.272 改了全局底部边距（8→24dp）、0.0.0.274/277 改了缩放，旧数据（0.0.0.221 的"末行距屏底 222px"）已过期。
- 实测两次，**不可比**：
  - ARC 侧（滑到底后静止）：可点行 2 个、**最大底边 180**，距屏底 **286px**；
    而设计值是 contentPadding 6dp(12px) + `ArcBottomTail` 40dp(80px) + 容器 24dp(48px) ≈ **140px**。
  - M3_CARD 侧（同一协议）：最大底边 **466**，距屏底 **0px**，但屏幕显示的是「唤醒词 / 页面风格」——**根本没到底**。
- 结论：两次都没法确认"确实在最大滚动位置"，所以**这条既不能确认有问题、也不能确认没问题**。
- **改用固定次数协议后（`docs/tools/bottom-probe.mjs`：先上滑 12 次到顶，再下滑 14 次到底）拿到可比数据**：
  - **M3_CARD**：到底时可点行最大底边 **396**，距屏底 **70px**；
  - **ARC**：到底时最大底边 **180**，距屏底 **286px**（可见：紧凑模式 / 网页控制台）。
  - ARC 尾部设计值 ≈ contentPadding 6dp(12px) + `ArcBottomTail` 40dp(80px) + 容器 24dp(48px) = **140px**，
    实测 **286px**，多出 **146px**。
- **最可能的原因（未证实）**：两条列表都用 `snapFlingBehavior`（吸附到**居中**），最后一项被吸到屏幕中间，
  剩下的空间就是"居中后两侧各一半"；ARC 的行更高（66dp），所以留白更大。
  要证实需读 `centerItemScrollOffset`，或临时关掉吸附对比一次。
- **假设已被实验推翻（0.0.0.277）**：临时关掉 ARC 的 `snapFlingBehavior`、把下滑次数提到 28 次再量 ——
  到底时最大底边 **179**、距屏底 **287px**，与开着吸附时的 **286px** 几乎相同（差 1px）。
  → **留白与吸附无关**，是结构性的。
- **二分结果（同日）**：临时禁用 `ArcBottomTail` 那个 item 再量 → 留白从 **287px 降到 198px**，
  即 tail 正好占 **88px**（40dp=80px + `spacedBy` 4dp=8px），与设计值吻合。
- 剩下的 **198px** 里，contentPadding(12) + 容器(48) 只占 60px，还有约 **138px**。
  这个数接近"把末项居中所需的一半视口"（视口约 370px、ARC 行高约 132px → (370−132)/2 ≈ 119px），
  所以**最可能是官方 `TransformingLazyColumn` 为保证末项也能居中而预留的尾部空间**（官方行为，不是 bug）。
  这一点**尚未直接证实**（要读 `centerItemScrollOffset` 或对照一套不用 Transforming 的列表）。
- 结论：ARC 的"多出 146px"里，**88px 是我们自己的 `ArcBottomTail`**（华为 8.1.1 遗留），
  其余是官方预留。若要收紧，只需删掉那个 tail —— 属观感调整，等用户定。
- 这条属**欠账③**；修法涉及观感，等用户定。
- **最终判定（同日，以截图为准）**：按"稳定后补 3 次"的协议滑到真末尾并截图
  （`docs/device/v2five/circle/arc-end-true-circle.png`）—— 目视黑区约 **160px**
  （最后一张卡底约 y≈305 到屏底 466），而同一状态 uiautomator 报"最大可点底边 180 / 距屏底 286px"。
  **两者矛盾** → 对**被等比缩放的风格**，uiautomator 的 bounds 与视觉位置对不上，这个数字不能用来量留白。
- 用图算账：160px ≈ contentPadding 6dp(12) + 容器 24dp(48) + `ArcBottomTail` 40dp(80) = **140px**
  （差 20px 属目视误差）→ **欠账③ 没有 146px 的异常，之前那条结论作废**；ARC 与 M3_CARD 同档，符合设计。
- 工具教训：`bottom-probe` 的"距屏底"只对**不缩放**（或缩放很轻）的风格可信；缩放风格必须看图。
- **像素级复核（新工具 `docs/tools/visual-gap.py`）**：直接在截图上找"中线附近最后一行非背景像素"，
  报它到屏底的距离。实测（都在真末尾的截图）：
  - **M3_CARD** `card-end-true.png`：最后内容行 y=389 → 留白 **76px**；
  - **ARC** `arc-end-true.png`：最后内容行 y=311 → 留白 **154px**。
  - 差值 **78px** ≈ `ArcBottomTail` 40dp(80px) —— 数字自洽。
- **欠账③结论（定稿）**：ARC 底部**没有异常**，多出来的就是那条**有意的 40dp 尾巴**（华为 8.1.1 遗留）。
  要不要去掉它换 78px 视觉空间，属观感问题，等用户定；去掉后 ARC 的留白会接近 M3_CARD（76px）。
- 从此"留白"一律用 `visual-gap.py` 量，不再拿 uiautomator 的数字。
  需要更可靠的定位手段（比如先滚到顶部再数固定次数的同向滑动），本次未取得。
- 旧数据（0.0.0.221）**明确作废**：它早于 24dp 边距与等比缩小两次改动。
**0.0.0.288 · 主界面副键"点不开/卡"：两处结构性修复 + 三条实测结论**
- **用户报的现象**：聊天页主键左滑弹出两个小副键，有时候很卡、点不开。
- **修复 1（指针抢夺）**：外层 `pointerInput` 原来**任何"横向不弱于纵向"的位移都 consume**，
  于是手指落在副键上带一点抖动时，副键的 `clickable` 会被祖先消费掉而取消。
  改成**只有真的成为横向拖动（>22dp 且横向占优）才 consume**。
- **修复 2（命中区随动画缩小）**：副键原来的 `scale(0.4→1)` 挂在**带 clickable 的外层**上 ——
  弹出动画进行中命中区只有 40%，手指落上去就像"点不开"。
  现在外层只负责位置与点击（固定 `Wear.Size.Touch` 命中区），缩放/透明度移到**内层视觉层**（graphicsLayer）。
- **实测**：
  - 完美点击（`input tap`）修复后 **4/5**；"滑出后立刻点"（动画进行中）**4/5** —— 两种时机一样好；
  - `dumpsys gfxinfo` 10 次开合：**91 帧 / 14 帧 jank（15.38%）**、p90 21ms、p95 28ms、Slow UI thread 4 次、Missed Vsync 0 —— 卡顿是真的，量级如此；
  - **试过并回退**：把 `offset` 也换成 `graphicsLayer.translationX`（想让动画只在绘制阶段跑）→
    真机 **`input tap` 命中率 0/6**（副键画在 ±50dp，但点不到），已回退为 `offset`。
- **踩坑（记下来免得再犯）**：`adb shell input motionevent DOWN` 与 `UP` 分两次命令发出**不构成一次手势**，
  我最初用它模拟"带抖动的手指点击"，得到 0/4，其实是**工具假象**；后来用不带移动的同类注入也一样 0/4 才暴露出来。
  真手指的行为只能靠用户或真实触摸注入，不能拿这个当证据。
- **顺带发现（需你定）**：V2 设置页**没有 baseUrl / apiKey / 端点**这些行 ——
  旧的「模型与端点」页在 V2 重构时没搬过来，现在只能在网页控制台改。这条我记进 PLAN P5-17，等你定要不要在手表上补。
- 版本 0.0.0.288 / versionCode 326。

**0.0.0.287 · ARC / SQUARE 行高各收 8dp（首屏多 2 / 1 条文本，可见区不切字）**
- **动机**：上一轮量出五套密度里 ARC 5 / SQUARE 5 个首屏文本最稀（M3_CARD 11、TERMINAL 16），
  行距是 M3_CARD 的 1.27× / 1.45×。这两套是"大卡/大方块"的身份，行距不该动；能动的是**行最小高度**。
- **改法**：ARC 的 `heightIn(min = 56.dp)` → **48dp**（正好是 Material 最小触控高度，不再往下压）；
  SQUARE 的 `SquareRowMinHeight` = identity 70dp → **−8dp = 62dp**。字不加不减、卡宽不变。
- **实测（真机，同轮）**：

  | 风格 | 行距 | 首屏文本 | 可见区裁切 | 淡出带越界 |
  |---|---|---|---|---|
  | ARC | 132px(66dp) → **116px(58dp)** | 5 → **7** | 0 → **0** | 0 → 2 |
  | SQUARE | 151px(75.5dp) → **135px(67.5dp)** | 5 → **6** | 0 → **0** | 0 → 1 |

- **回归**：滑杆巡检 `--sliders-only` **5/5**（两套高度变了以后 ± 仍然准）；单测 1442 条 0 失败；门禁 9/9。
- 圆图：`docs/device/v2five/circle/ARC-circle.png`、`SQUARE-circle.png`（行仍透气，没有挤压感；文字尺寸未变）。
- 版本 0.0.0.287 / versionCode 325。

**0.0.0.286 · TERMINAL 的滑杆终于能调（点一下走一档）**
- **缺陷（功能级）**：终端风格的行里**没有 ± 按钮**（那是 Material 风格的），字符条 `[■■■■■□□□□□]` 只显示不调 ——
  也就是说 0.0.0.285 之前，「温度 / 点阵密度」在 TERMINAL 里**根本调不了**，只能切风格或用控制台。
  §3.10.0g 那张"五套滑杆全绿"的表里，TERMINAL 那行其实一直是靠接口改的，这是覆盖漏洞。
- **修法**：滑杆行在 TERMINAL 里**改为可点**（`enabled = row.isActionable() || trailing is Slider`），
  点一下走一档；档位换算抽成纯函数 `nextSliderValue()`：可停靠点数按 Compose `Slider` 的定义是 `steps + 2`，
  所以一档 = `span / (steps + 1)`（温度 0..1.5/14 档 → 0.1；点阵密度 0..32/7 档 → 4dp），到顶后从下界回绕。
  `SettingsV2Screen` 的 TERMINAL 分支把宿主的 `onSliderChange` 接上（`onSlider`）。
- **踩过的坑**：第一版给滑杆步进也打了回显（`# 温度 -> 0.8`），而回显会触发"跟随到底" ——
  刚点的那一行立刻被滚走，**连点第二下就点到别的行**（真机：0.7 → 0.8 之后不再变）。
  改成滑杆步进**不打回显**（值本身就在行尾变，反馈够了），问题消失。
- **真机验证**：点温度行连续三下 **0.7 → 0.8 → 0.9 → 1.0** ✓。
  上界回绕（1.5 → 0）只有单测覆盖：真机上当时那一行落在时钟带（y=49），点不动，未取得画面证据。
- 守卫测试 `TerminalSliderStepTest`（5 条：温度 0.1/档、密度 4dp/档、到顶回绕、非整档值先吸附、退化区间）。
- 顺带：滑杆行现在也给 >  提示符（ctionable = isActionable() || trailing is Slider，两处：行前缀与 Enter 焦点），
  否则"能点但看不出能点"。TERMINAL 截图哈希 `7e79c59c`（banner 版本号 + 新提示符）。
- 版本 0.0.0.286 / versionCode 324。

**0.0.0.285 · TERMINAL 从子页回来会弹回第 1 页（修好）**
- **缺陷（真机复现）**：`SettingsV2Screen` 只给四套 Material 传了 `scrollToKey = restoreKey` / `onScrollConsumed`，
  `TerminalSettings` **一个都没收** —— 于是在终端风格里从「识别语言」子页选完一项回来，
  页脚从 **3/4 直接变 1/4**（列表弹到第 1 页，用户丢了位置）。0.0.0.284 之前一直存在，只是没被当成缺陷记下来。
- **修法**：`TerminalSettings` 增加 `scrollToKey` / `onScrollConsumed` 两个参数；
  收到 key 时用 `absoluteItemIndex(sections)[key]` 换算成项序号，`programmaticScroll = true` 后
  `state.scrollToItem(index)`（程序化滚动不许改焦点行），滚完回调清掉 `restoreKey`，
  避免下次进入又跳一次。`SettingsV2Screen` 的 TERMINAL 分支补上这两个参数。
- **真机验证**：从「识别语言」（3/4 页）进子页点「英语」→ 回到列表仍是 **3/4**，行显示「识别语言，英语」；
  再进去点「普通话」→ **3/4** 且行显示「识别语言，普通话」（修前是 1/4）。
- 守卫测试 `SettingsV2ScrollRestoreTest`（2 条：TERMINAL 收参数且真的滚、Screen 给五套都传同一个协议）。
- 版本 0.0.0.285 / versionCode 323。

**0.0.0.284 · 滑杆在五套里同源（TERMINAL 字符条抽成纯函数 + 一致性测试）**
- **做了什么**：把 TERMINAL 的字符进度条渲染从 composable 里抽出来，变成纯函数
  `terminalSliderBar(trailing, sliderText)`；数值文本**一律用数据层的 `row.sliderText`**，
  格子数只按 `round(frac × 10)` 算。之前这段逻辑埋在 `when` 分支里，没法直接测，两套实现容易漂。
- **一致性测试** `SettingsSliderConsistencyTest`（5 条）：数值文本必须来自 `sliderText`（不是自己再格式化）、
  格子数的四舍五入规则（0.3→2、0.7→5、0.8→5、0.9→6、1.2→8、1.5→10）、
  点阵密度换区间也对（0dp→0 格、16dp→5 格、32dp→满格）、越界值夹紧、退化区间（span=0）不除零。
- **真机同源证据**（同一偏好 `temperature=0.9`）：
  TERMINAL 显示 `[■■■■■■□□□□] 0.9`（6/10 = 60%），M3_CARD 显示 `0.9` 且滑块在轨道 **60%** 处 ——
  两套的"数"和"比例"一致。截图 `docs/device/v2five/`（p9-term-09 / p9-card-09）。
- 四套 Material 的截图哈希与 0.0.0.283 **逐字节相同**（这次只动终端里的一个纯函数 + 版本号）。
- 版本 0.0.0.284 / versionCode 322。

**0.0.0.283 · 四套 Material 风格接上表冠（官方 rotaryScrollable）**
- **缺陷（代码级确定）**：官方 `TransformingLazyColumn` **不会自动接表冠** —— 它只管触摸滚动。
  0.0.0.282 之前只有 TERMINAL 接了表冠（走自己的 `RotaryBus` 按行滚），
  M3_CARD / M3_LIST / ARC / SQUARE **一行都没接**（`grep rotary` 结果为空）。
- **修法**：新增 `common/SettingsRotary.kt` 的 `Modifier.settingsRotaryScrollable(state)`，
  内部用官方 `RotaryScrollableDefaults.snapBehavior(scrollableState = state)` + `FocusRequester` + `focusable()`，
  四套的列表 modifier 都挂上。TERMINAL 保持自己的按行逻辑（两套会打架，故意不挂）。
  踩坑：`TransformingLazyColumnRotarySnapLayoutInfoProvider` 在 1.7.1 里是 **internal**（编译报 "it is internal in file"），
  必须用 `snapBehavior(TransformingLazyColumnState)` 这个重载。
- **真机验证：未取得**（如实记）。两条注入路径都死了：
  ①`su -c "sendevent /dev/input/event0 2 8 1; …"`：`getevent` 无回显、logcat 无 `TerminalRotary: delta=`、画面不动（sendevent 返回 0）；
  ②`input roll 0 3`：同样无任何反应。TERMINAL（已知接通的对照组）也一样没反应 —— 说明**注入通道本身不通**，
  不是新代码的问题。真机效果需要**用户亲手转一下表冠**才能确认。
- **间接证据**：四套截图哈希与 0.0.0.282 **逐字节相同**（M3_CARD `a74b605f` / M3_LIST `0512cb85` / ARC `7c3245af` / SQUARE `2027ecaf`），
  只有 TERMINAL 变了（banner 版本号）→ 这次改动没有动任何布局/像素。
- 守卫测试 `SettingsRotaryWiringTest`（3 条：四套都挂 helper、TERMINAL 保持自己的按行逻辑、helper 用官方 snap 行为且不带 internal 类）。
- 版本 0.0.0.283 / versionCode 321。

**0.0.0.282 · 值列优先拿宽度推广到 M3_LIST / ARC / SQUARE（模型名不再截断）+ 滑块"拖不动"结案**
- **值列修复推广**：0.0.0.280 只在 M3_CARD 做了"标题退出权重体系"，另外三套还是标题/值各 `weight(1f)`，
  于是 `deepseek-v4-pro` 在 M3_LIST 上被截成 `deepseek-v4…`（0.0.0.281 真机截图）。同一条改法套到
  `M3ListStyle` / `ArcStyle` / `SquareStyle`：标题 `wrapContentWidth()`（上限 120dp，选项行不限）+ 值列吃剩余。
  **实测**：M3_LIST 值节点 **319×33px** 且文本完整；ARC / SQUARE 圆图上 `deepseek-v4-pro` 完整、无越界。
  M3_CARD 截图哈希与 0.0.0.281 **逐字节相同**（`a74b605f`），说明这轮没碰它。
- **滑块"拖不动"结案（库级）**：`SliderKt.class` 里没有任何拖动/指针代码（只有 `decreaseIcon`/`increaseIcon`），
  官方 Wear M3 `Slider` 就是**步进器**。同轮复测：`input swipe` 拖不动，tap 轨道 16→20、tap `+` 20→24 生效。
  → 不是 bug、也不是 adb 手势问题；`CONTEXT` 0.0.0.274 那条"必须真手指才能判定"的悬案就此关闭。
- 版本 0.0.0.282 / versionCode 320。

**0.0.0.281 追加 · P4 工程收尾三件（本轮只动 docs/tools，App 代码未改，版本号不涨）**
- **`bottom-probe.mjs` 删除**：它量的是 uiautomator bounds 不是画面，缩放风格给出错数字（实测 286 vs 154 留白），
  `visual-gap.py` 解同一个问题更干净 —— 留两份只会让下一个人用错那个。`INDEX.md` 工具表留一行说明"为什么删"。
- **`subpage-probe.mjs` 重写并跑通**：旧版卡在"找行"（60/120px 的 swipe 本机时灵时不灵、方向还反）。
  新版协议：连拍两帧判静止 → 按**行标题包含匹配**找行（兼容 `> ` 前缀）→ 目标行落在底部不可点带（y>400）就先上滚
  → 进子页（看到「返回」为准）→ 按**选项标签文字**点（容器在 TERMINAL 会被合并成 96px 高节点，中心会压到已选行上）
  → `/api/state` 校验 → POST 还原。
  **实测 4/5 子页绿**：回复风格→CONCISE、安全策略→NOVICE、特权执行→READ_ONLY、模型→deepseek-flash。
  **识别语言不进探针**：`asrDevPid` 不在 `/api/state` 里、`POST /api/settings` 也不认这个键，
  硬塞进来会让探针把语言留在被测值上（本轮真踩到一次：英语 + 语音识别被误关，已手工还原）。
  这一页由 `SETTINGS-V2-ACCEPTANCE.md` §3.8 的人工记录覆盖。
- **五份验收文档归并**：`SETTINGS-V2-ACCEPTANCE.md` 开头声明"唯一主文档 + 基线 + 历史清单"；
  `SETTINGS-AUDIT / SETTINGS-FUNCTIONAL-TEST / SETTINGS-SWEEP / SETTINGS-PAGEWALK / SETTINGS-REBUILD-V2`
  各加「历史文档（0.0.0.281 归档）」横幅，指向主文档，不再更新。

**0.0.0.281 · TERMINAL 数值条 5 格 → 10 格（跟得上 0.1 步进）+ P3-1/P3-2 量完不改**
- **P3-3 修好**：温度是 0..1.5 的 14 档步进滑杆（0.1 一档），而字符进度条只有 **5 格 = 每格 0.3** ——
  按 + 从 0.7 到 0.8，数字变了、格子**一格不动**，看着像没反应。
  改成 **10 格 + 四舍五入**：0.7→5 格、0.8→5 格、0.9→6 格、1.0→7 格，每按一次基本都能看到变化。
  为什么不是 15 格（= 0.1/格，完全 1:1）：`[■■■■■■■□□□□□□□□] 0.7` 是 17 字符 ≈245px，会把标题列挤没。
  守卫测试 `TerminalBarTest`（4 条：格子数、半量、每档动格、满量）。
- **P3-1 密度试验（试了并回退）**：把卡片内边距垂直 4dp→2dp 后实测「温度」标题只上移 **4px**、
  滑块行高 67→66px，**一屏卡片数不变**（都还是 3 整卡 + 1 半卡）—— 因为每张卡被 `heightIn(min = 40.dp)`
  撑住，内边距在 2~4dp 之间不影响行距。**结论：保持 10/4**；卡间距是官方 `Arrangement.spacedBy(4.dp)`，本来就没改。
  三处 Card 的 padding 收成一个常量 `M3CardInnerPadding`，以后调密度只改一处。
- **P3-2 渐隐带与首末行（M3_CARD，像素）**：时钟文字 y=[8,46]，分区头「连得上」y=[74,94]，首卡 top **124**
  —— 不重叠，钟到标题 **28px**；滚到列表末尾，最后一行「网页控制台」底边 **y=389**，到底留白 **76px**
  （`visual-gap.py`），整行都在不可点带（≥410）之上 ✓。
- 版本 0.0.0.281 / versionCode 319。

**0.0.0.280 · M3_CARD 值列优先拿宽度（模型名不再截断）+ 点击加取证日志 + P2 巡检收尾**
- **修复（圆的观感缺陷）**：M3_CARD 行里标题列与值列原来各 `weight(1f)`，等于把卡内宽劈成两半，
  15 字符的 `deepseek-v4-pro` 被截成 `deepsee…`（0.0.0.278 圆图实测）。
  **第一版试错并撤回**：把标题改成 `weight(1f, fill = false)` —— 真机值列仍是 141px（≈一半），
  因为权重是按比例**预留**空间的，`fill=false` 只是不许撑满自己那份，剩下的不会转给别的子项。
  正解：标题**退出权重体系**（`wrapContentWidth()` + 选项行不限、其它行 120dp 上限），值列吃剩余宽度。
  **实测**：值列 **141px → 232px**，模型名从 `deepsee…`（7 字符+省略号）变成完整 `deepseek-v4-pro`（15 字符），
  卡宽不变、其它行未动。守卫测试 `valueColumnGetsTheRemainingWidth`。
- **顺手修**：子页选项行标题也被 120dp 截断（`deepseek-v4-p…`）→ `choiceOption` 行不设上限，圆图确认完整。
- **P2-2 收尾（6/6）**：六个选项子页全部走通并还原 —— 回复风格 CONCISE / 安全策略 NOVICE / 特权执行 READ_ONLY /
  识别语言 英语→普通话 / 模型 deepseek-flash→v4-pro / 供应商（只有 1 个配置）。
  其中模型、特权执行在 **M3_CARD** 上测，其余在 **TERMINAL** 上测，两条渲染路径都覆盖。
- **P2-3 复测**：温度滑杆 0.7→0.8→0.9→0.8→0.7；点阵密度 16→20→24→20→16（都点 ±，都回到原值）。
- **取证手段**：`TerminalStyle.activate()` 加 `activation row=<key> actionable=<bool>` 日志 ——
  以前"这一下点到了哪一行"只能猜坐标（0.0.0.278 为此写错过一条结论），现在能直接在 logcat 对账。
- 版本 0.0.0.280 / versionCode 318。

**0.0.0.279 · TERMINAL 六个选项行"点不动"修好（子页真的会显示）+ 开关值改为读偏好**
- **缺陷 A（选项行死胡同）**：两个原因叠在一起 —— ①`TerminalStyle` 的 `clickable(enabled=…)` 只认
  `Toggle`/`Chevron`，选项行（`Value`+`choice`）被判成不可点；②`TerminalSettings` 收的是**完整 sections**
  而不是 `shownSections`，所以即使点中了也只会 `activeChoice = row`、子页永远不显示。
  `firstActionableAfter`（Enter 焦点）也用同一套窄判据，选项行连焦点都拿不到。
  修法：`enabled = row.isActionable()`、焦点判据同样用 `isActionable()`、`sections = shownSections`、
  行激活统一走宿主 `handleRowClick`、可交互行（含选项行）显示 `>` 提示符、选项行读屏补"当前值，打开"。
  **真机验证**：点「回复风格」→ 子页出现（`# 回复风格 / > ‹ 返回 / > 简洁 / > 均衡 ✓ / > 详细`，1/1·4L）；
  点「简洁」→ `replyStyle: BALANCED → CONCISE`、子页关闭、列表显示「简洁」✓。
- **缺陷 B（开关不跟偏好）**：删掉 `toggles[row.key]` 本地 Map，开关显示值直接读 `RowTrailing.Toggle.checked`。
  **真机验证**：`POST {"replyStyle":"BALANCED"}` 后屏幕自己从「简洁」变回「均衡」，
  且与改动前那张帧**逐字节相同**（`7e727d29f0643647…`），即无需退出重进。
- **撤回 0.0.0.278 的一条错误结论**：「TERMINAL 下半部可点区比画面低一行 44px」是**错的**。
  真相是 TERMINAL 自己会滚：每次动作追加回显后 `scrollToItem(底)`、子页关闭后 `restoreKey` 回滚父行，
  这一跳发生在我"截图"和"点击"两次工具调用之间（隔几秒），所以我点的其实是跳完后的位置。
  **静止时画面即命中**（子页 225→普通话、主列表 326→回复风格 都对）。
  正确姿势：连拍两帧比哈希确认静止再点（`docs/tools/p2-tap.ps1`）。
- **P2-2 覆盖率**：回复风格 ✓ / 安全策略 ✓（STANDARD→NOVICE→还原）/ 识别语言 ✓（普通话↔英语，子页 ✓ 跟得上）/
  供应商 ✓（只有 1 个配置）；模型、特权执行**未验**（点开时命中隔壁行，属上面那条"动的时候别点"）。
- 单测 **1422 条 / 220 套件 / 0 失败**（新增 `everyChoiceRowIsActionable`、`choiceRowTakesFocus`；
  改写两条旧断言：`promptMarksOnlyActionableRows` 原来钉"只看 Toggle/Chevron"、
  `terminalRowsArePrintedNotFadedInAndAreExecutable` 原来钉"必须有本地 mutableStateMapOf" ——
  两条的前提都被真机推翻，注释里写清了旧前提错在哪）。
- 版本 0.0.0.279 / versionCode 317。五套截图 distinct **5/5**：M3_CARD `136b6c46` / M3_LIST `86acfe10` /
  ARC `6c5aa303` / SQUARE `8d78e0a1` / TERMINAL `fb05f203`（只有 TERMINAL 的哈希变了 —— 选项行多了 `>`，
  另外四套与 0.0.0.278 逐字节相同，说明这次改动只碰了终端风格）。完整门禁 **9/9**（退出码 0），
  而且门禁的"子页证据"这一项**第一次取到**（`docs/device/subpages/subpage.png`），正是这条缺陷修好的副作用。

**0.0.0.278 巡检追加 · P2-1 六开关真机重跑（6/6）+ 挖出三个缺陷（本轮只改文档与工具，不动 App 代码，版本号不涨）**
- 六个开关逐个真机点击：振动 / 设备状态 / 天气 / 联网搜索 / MCP / 省电模式，**每个都在 `/api/state` 上看到翻转**，
  收尾全部还原（dev=False、其余 True、animations=True、temp=0.7、reply=BALANCED、style=TERMINAL）。
- **还原为什么走 API 不走第二次点击**：TERMINAL 每翻一次开关就在末尾追加动作日志（`# 振动 -> OFF`）并**自动滚到底**，
  列表位置随即变，同一坐标的第二下会落到别的行（实测第二下毫无反应）。所以"点得动"用真机点证明、"还原"用 `POST /api/settings`。
- **缺陷①（中）TERMINAL 下半部"看到的行点不到"**：同一静止帧，天气画在 y≈376，而可点矩形是 y=[314,350]（中心 332）。
  点 328 → 翻转**天气**；点 376（画面位置）不动。即点击跟可点矩形、画面偏下一行 ≈44px。
  对照 M3_CARD 无偏差（温度 dump 中心 340 = 画面 340）→ **TERMINAL 特有**（唯一"每行各自 CircleFit + 18dp 硬裁剪"）。
- **缺陷②（高）控制台写开关，手表页不刷新**：`POST {"isMcpEnabled":true}` 后 `/api/state`=True，TERMINAL 里仍是 `[ OFF ]`；
  退出重进才变。三个字段各复现一次。疑因 `toggles[row.key]` 本地 Map 只由本页点击更新。
- **缺陷③（低）M3_CARD 模型名截断**：`deepseek-v4-pro` 显示为 `deepsee…`。
- 新增三个巡检脚本（都写进 `docs/PLAN` §6 与 `INDEX`）：`p2-top.ps1`（回固定页，⚠️无 snap 会漂）、
  `p2-shot.ps1`（`adb exec-out` 取字节精确 PNG，绕开 PowerShell 把 PNG 写坏）、`p2-tap.ps1`（连拍判静止→点→读→存前后帧）。
- 踩坑记录：`adb exec-out screencap -p > x.png` 在 PowerShell 里会得到 UTF-16 垃圾（60236 字节的"PNG"）；
  脚本化时参数块里放中文注释会被解析成"意外的标记 )"（文件编码按 ANSI 读），脚本一律写 ASCII。
- **推送仍未成功**：`6ec0686` / `346f2ab` 留在本地，报 `schannel: server closed abruptly (missing close_notify)`，
  轮换 140.82.112–121.4 全失败；TCP 443 可通，属 TLS 中断。

**0.0.0.278 · P1 落实全权决策（删 ARC 尾巴 / 副标题缩短 / 决策 B 试后回退）**
- **决策 A 落地**：删掉 ARC 的 `ArcBottomTail` item（华为 8.1.1 遗留）。像素实测（`visual-gap.py`）：
  到底留白 **154px → 76px**，与 M3_CARD 的 76px 一致；圆图确认最后一张卡完整、没被手势带吃。
- **决策 C 落地**：副标题「越高越发散」→「**越高越散**」。圆图确认第 3 张卡的副标题**不再出省略号**（D9 收口）。
- **决策 B 试了并回退**：去掉 M3_CARD 的 `CircleFit`（只留官方 `SurfaceTransformation`）后，
  宽度比从 0.849 改善到 **0.959**，但 `circle-clip-probe` 立刻报**可见区越界 1 处** ——
  分区标题「连得上」在 y=[68,107]、x=32 越出圆外。官方那套只做等比缩放、不按弦长收窄，边角文字仍会被切。
  → **恢复 CircleFit（两套叠加）**，理由写进代码注释。这条决策作废，记为"已试不可行"。
- **决策 E 复核**：步进滑杆真机点右端 0.7→**0.8**→**0.9**、点左端 →**0.8**，还原 0.7。
- 版本 0.0.0.278 / versionCode 316。
**0.0.0.277 · 按弦长反算压低下限，五套"可见区越界"清零**
- 做法：M3_LIST 0.80→**0.72**、SQUARE 0.88→**0.82**、TERMINAL 1.00→**0.73**（数字按弦长反算，不是拍脑袋）；
  TERMINAL 的两处 `CircleFit` 原来传**硬编码 0.94**、没读 `motion.edgeScaleMin`，一并改成读表。
- **复测（`circle-clip-probe.mjs --all`）**：M3_CARD 0/11、M3_LIST 3 处但**可见区 0**、
  ARC 0/5、SQUARE 0/5、TERMINAL 3 处但**可见区 0** —— 剩余越界点全部落在底部淡出带（y≥410）。
- 工具增加"淡出带 / 可见区"分类，**退出码只看可见区**，现在 **exit=0**。
- **自我纠偏**：第一版把 M3_LIST/TERMINAL 压到 0.66，是按"最底边"算的 —— 过狠（14sp 会缩到 9.2sp）。
  按**可见区**反算只需 0.72 / 0.73，同样零可见越界，字大 0.9~1sp。已改。
- 判据 `SettingsV2MotionTest` 原本钉"终端不缩放（1.0）"，已按实测改为"必须缩且 ≥0.6" ——
  旧断言的前提（终端不缩也不切字）被真机数据推翻。
- 五套重拍 distinct 5/5：M3_CARD `10c379cb` / M3_LIST `86ba025b` / ARC `6c5aa303` / SQUARE `8d78e0a1` / TERMINAL `e11967f9`。
**0.0.0.276 追加 · 五套圆屏越界普查（新工具 `circle-clip-probe.mjs`）**
- 新工具：按圆方程逐点判定**文本节点**是否完整落在半径 233 的圆内；`--all` 依次量五套并还原。
  输出每处越界的点坐标，写 `build-logs/circle-clip.json`。
- **实测（0.0.0.277，ARC 已修后）**：

| 风格 | 文本节点 | 越界 | 位置 |
|---|---|---|---|
| M3_CARD | 11 | **0** | — |
| M3_LIST | 8 | **3** | 温度 y=[378,414] 左边 x=64；越高越发散 y=[414,445]；0.7 y=[399,425] |
| ARC | 5 | **0** | （上一轮已修 26→30dp） |
| SQUARE | 5 | **2** | 连得上 y=[86,120] 左角 x=48；模型 y=[344,381] 左角 x=48 |
| TERMINAL | 16 | **6** | banner 左边 x=32；工具与 MCP y=[417,450]；6/7 启用 y=[453,466]（已到屏幕最底）等 |

- **根因**：这三套的 `CircleFit` 下限（M3_LIST 0.80 / SQUARE 0.88 / TERMINAL 0.94）不足以让内容缩到该高度的弦长以内。
  按弦长反算，要完全消除越界大约需要 **M3_LIST ≈0.66 / SQUARE ≈0.82 / TERMINAL ≈0.66**。
- **这是取舍，不是纯 bug**：把下限压到 0.66 意味着边缘项只有三分之二大。
  两条路（等用户定）：①压低下限、彻底不切字；②保持下限，接受"淡出区里的越界"（但 SQUARE 的「连得上」在 y=86，**不在**淡出区）。
- 工具本身修了一个入口缺陷：原来无条件先按 BACK，会把已打开的设置页关掉（通知栏一弹就全失败）；现在"已在设置页就直接量"。
**0.0.0.276 · ARC 行内边距 26dp → 30dp（修掉文字被圆弧切）**
- 发现：0.0.0.274 去掉 `edgeAppearance` 的缩放后，ARC 成了全项目唯一**完全不缩放**的风格
  （它本来就没有 CircleFit，身份是"外侧贴屏"）。
- **实测越界**（真机 dump + 圆方程逐点判定）：首屏 5 个文本节点里 **2 个落出圆外** ——
  `模型` 左下角 (52,388)、`deepseek-v4-pro` 右下角 (414,382)，各越界约 **7px**（该高度圆内可用区从 x=59 起）。
- 修法：ARC 行内边距 26dp（52px）→ **30dp（60px）**，刚好盖住。
- **复测**：同一判据下 **5/5 全部落在圆内**（cut 0）。
- 判据现状：这条目前靠**人工脚本 + 真机 dump**，没有进单测（圆方程判定需要真实屏幕尺寸与布局位置）。
**0.0.0.275 追加 · ARC 在等比缩小改造后"只淡出不缩放"，后果待量**
- 0.0.0.274 把 `edgeAppearance` 的缩放去掉（只保留 alpha），而 ARC **本来就没有 CircleFit**
  （它的身份是"外侧贴屏"，包了就不是贴边）。于是 ARC 现在是**全项目唯一完全不缩放**的风格。
- 从 `docs/device/v2five/circle/ARC-circle.png` 看：卡片仍是满宽贴边，上下两端靠淡出；
  **卡片的直角被圆弧裁掉**（这是贴边身份的必然），文字看起来完整 —— 但**这是"看起来"，没有测量**。
- 想用 `card-density.mjs` 量文字是否落进圆内时，设备前台被系统通知栏抢走（`refsysui`），
  三次上滑都没进设置页 → **本轮未取得**。
- 待定：ARC 要不要保留一点点几何缩放（比如 0.98）来避免直角被裁太狠 —— 这属于观感，等用户定。
**0.0.0.275 · 温度滑杆改步进（0.1 一档）—— 修掉"中间值选不出来"**
- 病根（真机实测）：连续滑块（steps = 0）在触摸下**只认点击、且点击吸到最近一端**（15/30/50% → 0，85% → 1.5），
  慢拖 2000ms 也无效 —— "设成 0.75"根本做不到；步进滑块（点阵密度 steps=7）却能点哪跳哪。
- 改法：温度 `sliderSteps` 复用既有 `SettingsValueMath.TemperatureSteps`（**14 档 = 0.1 一档**），
  两处 RowSpec（示例 + 实值）都改。
- **真机验证**：滑杆 x=[61,405] cy=274（安全区），点右端 x=391 → 0.7 → **0.8** → **0.9**；
  点左端 x=75 → 0.9 → **0.8**。每次正好 0.1 一档。
- 判据 `SettingsV2WritableTest` 原本断言"必须是 steps=0（否则标题被挤没）"，已改成断言步进值，
  并写明理由（步进实测可点、两行布局下标题没被挤 —— 点阵密度一直如此）。
- 截图：`docs/device/v2five/circle/slider-stepped-circle.png`（− 刻度 + 的形态）。

**0.0.0.274 追加 · 真机验证（设备回来后）**
- 五套重拍 distinct **5/5**，哈希全变：M3_CARD `867ce544` / M3_LIST `8482bf02` / ARC `8b1e9345` / SQUARE `dfddcfbb` / TERMINAL `873d82da`。
- **观感**：M3_CARD 首屏「供应商」明显比「模型」小，但**比例没变**（文字跟着等比变小，卡片没有被压扁）；
  副作用是**好的**：`温度` 的副标题「越高越发散」**完整显示**了 —— 等比缩放不改布局宽度，省略号问题（D9）在这个位置消失。
- **像素实测**（截图量卡片左右边，阈值 25/40/60 三档一致）：`模型`（中间）x=[26,461] **宽 436px**；
  `供应商`（靠上）x=[48,417] **宽 370px** → 比值 **0.849**。
- **发现**：0.849 比公式预期的 ~0.94 更小 —— 因为 M3_CARD **两套缩放叠着**：
  官方 `SurfaceTransformation` + 我们的 `CircleFit`。也就是说 M3_CARD 缩得比其它四套狠。
- 待定（要用户看）：这个方向对不对；若嫌缩太多，M3_CARD 可以只保留官方一套（去掉 CircleFit）。
- **D8 回归（0.0.0.274 换缩放机制后必须复验）**：M3_CARD 滚到列表最底，可点节点 4 个，
  **最大底边 396**（不吃点击带≈420 起）—— 仍然没有一行落进去。（0.0.0.273 时是 404，新机制下更靠上 8px。）

**0.0.0.274 · 圆屏收边改成「等比缩小」（用户点名：形变太丑）**
- 用户原话：「它可以整体缩小，它为什么一定要形变呢？让元素都挤压在一起……至少有得有个线度，不能完全挤压吧。」
- **病根**：`CircleFit` 之前只收**宽度**（左右 padding 到弦长、高度不变）——靠近上下两端的行被压成宽扁条，
  比例失真；而且 `edgeAppearance` 还额外乘了一次缩放，同一行被两个各算各的系数压缩两次。
- **现在**：
  1. `CircleFit` 按弦长算 0~1 的**等比系数**，用 `graphicsLayer` 同时缩两轴 —— 元素只变小、不变形；
     取"上边/中线/下边"三处弦长的**最小值**（整块都落在圆内）；下限 = 该风格自己的 `edgeScaleMin`；
  2. `edgeAppearance` **只做淡出**，不再缩放（几何缩放全项目只有一处）；
  3. 下限值：M3_CARD 0.76 / M3_LIST 0.80 / ARC 0.94 / SQUARE 0.88 / TERMINAL 0.94。
- 实测阶梯（466px 屏，元素高 48px）：y=233（正中）0.995、y=200 0.970、y=150 0.888、y=40 及以下 0.76（下限）。
- 判据：`CircleFitMathTest` **7 条**（正中满缩放、弦长公式、单调、**下限必须兜住**、上下对称、顶<中、
  **逐套下限**：每条 style 读自己的 `edgeScaleMin` 并断言贴边时停在它上面）。
  **变异验证**：把 `circleFitScale` 改成忽略 `minScale` → 立刻红（「M3_CARD 在 y=30 必须停在自身下限 0.76（实际 0.2255）」）。
  顺带修正一条被污染的判据：`SettingsV2StaggerFrameTest` 原来比"两行位移相等"，而 `boundsInRoot` 会把
  graphicsLayer 缩放算进去、第一帧缩放尚未算出 → 基准不可比；改成"末尾两行都停住"（更直接）。
- **未验证**：改完时设备离线，**没有真机截图**。上机第一件事：五套各截一张圆图，确认"变小不变形"。

**0.0.0.273 追加 · 副标题截断：查明是既有问题，并更正我自己的测量方法**
- 现象：M3_CARD 首屏第三张卡（温度）的副标题渲染成「越高越…」。
- **查明**：把 `docs/device/v2five/before-261/M3_CARD.png`（0.0.0.260 时代）与今天的截图裁同一区域并排看，
  **两张都是「越高越…」** —— 所以它既不是 24dp 底部边距引入的，也不是 4dp 间距引入的，是既有问题。
- **方法更正（重要）**：我此前用 `card-density.mjs` 得出"首屏 11 个文本节点全部完整、零弧切"，那是量
  **矩形是否落在圆内**，**根本检测不到省略号** —— 省略号是渲染层效果，语义节点里仍是完整字符串
  （dump 里是「越高越发散」）。**"没被弧切" ≠ "完整显示"**。
- 该问题仍未修。三个选项（都需要用户定，因为都动观感）：
  a) 缩短文案（如「越发散」）；b) 副标题允许两行（卡变高）；c) 保持现状。
- **再补一条：JVM 也测不了**。写了临时探针读 `TextLayoutResult`，Robolectric 下结果是
  `width=6 height=36 overflow=false ellipsized=false` —— 字体度量是桩，6px 宽毫无意义。
  所以这条**只能看图判**（现有两张图都显示省略号）。探针已删，不留在仓库里误导人。

**0.0.0.273 追加 · 设备回来后补验：D8 成立、门禁 9/9、五套重拍**
- **D8 真机验证（此前一直挂"未验证"）**：M3_CARD 滚到列表最底，dump 所有 `clickable=true` 节点，
  **最大底边 = 404**（x=[92,374] y=[323,404]）；不吃点击带约从 **y≈420** 起、24dp 边距后的视口底是 **418**。
  也就是说：现在没有任何可点行落进那条带。修前同一列表末卡一直延伸到 **y=466**，
  且实测 `tap y=412` 能开子页、`y≥425` 无反应。
- **完整门禁 9/9**（设备在线时第一次全绿）：构建 ✓ / 单测 1413 条 0 失败 / APK 3.83MB / 设备在线 /
  安装 0.0.0.273 / 进入设置页 / 四分区按序 / 卡片几何采样 / 控制台 E2E 72/72。
  两条子页证据也都取到了（`subpage-choice.png` / `subpage.png`）。
- **五套重拍**（底部边距与卡间距都改了，哈希全变，符合预期）：
  M3_CARD `a1c157483c1e` / M3_LIST `5dd4920e3e14` / ARC `2bf32f7b9394` / SQUARE `883609863050` /
  TERMINAL `317a345e2803`，distinct **5/5**。
  **M3_CARD 行距 85px → 81px**，正好等于间距 6dp→4dp 的 2dp（4px）——数字与改动对得上。
- **观察（未结论）**：这次 M3_CARD 截图里「温度」副标题呈现为「越高越…」（省略号）。
  它在 0.0.0.270 的对比图里也出现过，但当时同位置的 dump 是完整文本 —— 说明与**边缘缩放/滚动位置**有关，
  不能断定是 24dp 改动引入。设备随后再次掉线，**未能复核**，下次上机第一件事就是量这个。

**0.0.0.273 追加 · 工具里的 `crown()` 改成手指滑动（整套 sweep 之前是空操作）**
- 事实：`docs/tools/nav.mjs` 的 `crown()` 一直用 `sendevent /dev/input/event0 … REL_WHEEL`，
  而 event0 是本机 `qpnp_pon`（电源键），**到不了应用**（0.0.0.261 已查明）。
  建立在它上面的 `sweep-pages.mjs` / `sweep-settings.mjs` / `watch.mjs` 的滚动**一直是空操作** ——
  这些工具的"滚动后取证"结果不可信。
- 改法：`crown(delta, n)` 换成手指滑动，换算「一格 ≈ 1/8 行 ≈ 19px」，单次手势 60–350px、超额分次；
  签名不变，调用点不用改（`crownTo()` 也跟着修好）。
- **未在设备上验证**（改这段时 adb 仍离线）。上机第一件事：`crown(-5, 8)`（≈一行）核对位移。

**0.0.0.273 追加 · 试过给"底部边距"加 JVM 判据，但没有鉴别力，已删**
- 想法：渲染 → `performScrollToNode(末行)` → 断言末行底边 ≤ 视口高 − 24dp，用字面量 24f 而不是常量。
- **变异验证失败**：把 `SettingsV2BottomInset` 改回 8dp，`--rerun-tasks` 强跑（1m2s，确实执行了），
  测试**仍然绿** —— 因为滚到位时末行并不落在视口底边，两种边距下都满足断言。
- 结论：这条**只能真机验**（系统手势带是设备属性，Robolectric 里不存在）。测试已删除，
  不留没有鉴别力的守卫（"不要为了让测试变绿而放宽断言"同样适用于"不要留证明不了东西的测试"）。
- 附带教训：Gradle 有时把 `:wear:testDebugUnitTest` 判成 UP-TO-DATE（改主源后仍 2s 返回），
  做变异验证必须加 `--rerun-tasks`，否则会得到"改了也没红"的假结论。

**0.0.0.273 · 卡间距对齐官方默认；把剩下的官方差异算清楚**
- 官方 `TransformingLazyColumn` 默认 `verticalArrangement = Arrangement.spacedBy(4.dp)`；
  M3_CARD 之前自写 **6dp**（无谓偏离），已对齐 4dp。
- 官方 `CardDefaults.ContentPadding` = **12dp 横 × 12dp 竖**（`javap` 读 1.7.1 实测）；
  我们 M3_CARD 用 **10 × 4**。**这是有意的密度取舍**，不是漏做：
  按 12/12 每张卡会高约 16dp（32px），首屏卡片数从 2 掉到约 1.5 —— 代价写在 D6 里等你定。
- **已知结构差异（记录在案）**：官方推荐 `ScreenScaffold(contentPadding = …)` 并把 `contentPadding`
  透传给列表；我们这五套是**自建 Box + 显式 padding**，因为 `ScreenScaffold` 的 `timeText` 槽位只把内容
  登记进 `LocalScaffoldState`、要靠 `AppScaffold` 才绘制（旧设置页踩过，代码注释 L236 有记录）。
  换算结果：顶部/底部的**数值**已对齐官方 10%（24dp），差的只是"谁提供"这一层。

**0.0.0.272 · 底部安全边距改回官方值 24dp（D8 的根因）**
- 事实（`javap` 读 1.7.1 的 `compose-material3-1.7.1.aar`）：
  `PaddingDefaults.verticalContentPaddingPercentage = 10.0f`、
  `ScreenScaffoldDefaults.ContentPadding = PaddingValues(horizontal = 5.2%, vertical = 10%)`，上下各一份。
  233dp 屏上 ≈ 23.3dp ≈ **24dp**。我们的顶部是 24dp（对），**底部只有 8dp**（错）。
- 后果正是 D8：末行落进屏幕底部约 40px 不吃点击的带（真机 `y=412` 可点、`y≥425` 无反应）。
  24dp = 48px > 那条带。
- 改动：`SettingsV2BottomInset` 8dp → **24dp**（不是拍脑袋的 44dp，是官方值）。
  判据：`SettingsV2ArchitectureGuardTest.theBottomInsetIsTheOfficialTenPercent`（≥24dp 且 ≤32dp），
  以及 `SettingsV2ScreenTest` 里原本钉 8dp 的断言改成 24dp（改的是**有出处的期望**，不是放宽）。
- **未验证**：设备自 06:10 起 adb 离线，**没有真机实测"末行现在能点开"**。上机第一件事就是验这个。

**0.0.0.271 追加 · 发现「屏幕底部约 40px 不吃点击」**
- 现象（真机实测，同一行 特权执行）：`tap y=412` → 正常打开子页（`特权执行 | ‹ 返回 | 只读 | 工作区 | 全权限 ✓`）；
  `tap y=425 / 430 / 437` → **毫无反应**。单元格本身 clickable 且 bounds 覆盖到 y=466。
- 结论：屏幕最底下一条带（约 40px ≈ 20dp）不接收触摸 —— 最可能是系统手势区。
  后果：**列表最后一行永远有一部分点不动**，而内容区底部内边距只有 `SettingsV2BottomInset = 8dp`，
  最后一行没法滚出这条带。
- 已记为 `docs/DECISIONS-PENDING.md` 的 **D8**（要不要把底部内边距提到 40dp 让末行能滚干净）。
- 顺带做了一次 V2 设置页巡检：供应商 / 模型 / 回复风格 / 安全策略 四行
  **打开 ✓ + 子页标题与行名一致 ✓ + 有返回行 ✓**；识别语言仍需更深滚动才能取到（本轮未验）。

**0.0.0.271 · 「关掉动效」现在真的覆盖设置页（此前完全无效）**
- 缺陷：`AgentPreferences.animationsEnabled` 只在 `AppScreen.MAIN` 分支被投进 `LocalAnimationsEnabled`，
  设置页拿到的是默认值 true；而且 V2 的动效代码**从没读过这个开关**。
  所以用户关掉动效后，设置页照样逐行入场 —— 与"关掉动效是一件全局的事"的承诺相悖。
- 两处修复：①`ChatApp` 的 SETTINGS 分支也提供 `LocalAnimationsEnabled`；
  ②新增 `rememberStyleMotion(style)`：开关关掉时把 `staggerMs/enterMs/enterSlide` 归零
  （`edgeAppearance` 是随滚动的收边、不是动画，保留），五套风格都改用它。
- 判据两条：`SettingsV2StaggerFrameTest.withAnimationsDisabledRowsDoNotSlide`（关掉后 120ms 内位移必须为 0）；
  架构守卫 `theAnimationsToggleIsProvidedToTheSettingsScreen`（ChatApp 的 SETTINGS 分支必须 provide 且包住 Host）。
- **变异验证**：把 `return if (enabled) base else …` 改成 `return base` → 立刻红
  （`start=151.8 after=144.77`，7.03px 位移），已回退。
- 未验证：真机上"关掉动效后肉眼看不出入场"没有录屏证据（动效 <300ms，screencap 抓不到），
  只有 JVM 位移判据 + 源码接线守卫。

**0.0.0.270 追加 · 修好"子页证据永远取不到"（工具缺陷，连红多轮）**
- 现象：`release-check` 每次报「子页证据：未取得（目标行没在 16 步内出现）」，等于每次发布都少一张证据。
- 根因两条：①`subpageShot` 用 **`crown()`** 滚动 —— 那个注入到不了应用（0.0.0.261 已查明），
  整段等于"原地 dump 16 次"；②第二个目标写的是「网络与请求」，**这页在 IA 改版后已不存在**。
- 修法：改成"小步滑动 150px + 每步 dump"（一次滑太远会和 snapFling 打架）；第二个目标换成首屏就能点的「模型」
  （选项子页，顺带把 `checkable/checked` 语义拍进证据）；两次顺序调换 —— 先拍首屏的、再拍要滚的。
- 顺手修：`geometry()` 里的"先滚到顶"原来也是 `crown(-5,200)`（同一条死路），现在改成"退出再进入"真复位；
  并把 `SETTINGS_RE` / `enterSettings` 提到模块级（否则 `geometry()` 引用不到，会 ReferenceError）。
- 实测：两条证据都取到了（`docs/device/subpages/subpage-choice.png` / `subpage.png`），门禁 9/9。

**0.0.0.270 追加 · 换风格「重启仍在」真机端到端验证**
- 历史上这条坏过（Host 注释：真机上怎么切都不变、重启回默认档，因为读的是内存态）。
- 复验链路：选择器点「贴边卡」→ `settingsStyle=ARC` → `am force-stop` → 重启 → 仍 `ARC`
  → 渲染复核 `供应商` left=54px、卡片 x=[2,464]（贴边）。三步都对，验完已还原 BALLOON。
- 记进 `docs/SETTINGS-V2-ACCEPTANCE.md` §5.1。

**0.0.0.270 追加 · 一屏可见项测量工具 + D6 结论自我更正**
- 新工具 `docs/tools/card-density.mjs`：进设置页 → dump → 按**圆方程**判每个文本节点的矩形
  是否完整落在半径 233 的圆内（四角 + 四边中点），输出"完整可见 / 被弧切"并写 `build-logs/card-density.json`。
  `--all` 会依次切五套风格再还原。
- 基线（0.0.0.270 实测）：M3_CARD **9/9 完整**、M3_LIST 5/6、ARC 4/5、SQUARE 5/5、TERMINAL 16/22。
- **据此推翻我上一轮对 D6 的推荐**：`M3_CARD` 首屏一个文本都没被弧切，
  所以"第三张卡副标题被截"不成立 —— 两张对比图是不同滚动/缩放状态下拍的，不能比。
  D6 的真实差异只剩"第三张卡标题上移 19px"。已把 `DECISIONS-PENDING.md` 的 D6 推荐改回 **a（保持现状）**。
- 教训：**视觉对比图必须同一滚动位置、同一缩放状态**，否则拍的是两件不同的东西。

**0.0.0.270 · 「已选中」改成 `Modifier.selectable` —— 真机已验证（改成 checkable/checked 投影）**
- 上一轮（0.0.0.269）说"真机未生效"，**是我的判据错了**：`selectable` 在无障碍树里投影成
  **`checkable="true"` + `checked="true"`**，不是 `selected="true"`。我按 `selected` 去 grep，当然为 0。
- 现在的实现：选项行用 `Modifier.selectable(selected = row.selected, role = Role.RadioButton, onClick = …)`，
  四套风格都接（M3_CARD 走"不可点 Card + selectable"，其余三套替掉 clickable）。
- **真机实测**（M3_CARD 与 M3_LIST 各验一次，dump 同一个子页）：
  `checkable="true" checked="false"`（未选中项）与 `checkable="true" checked="true"`（当前项）成对出现。
- 判据：`SettingsV2OptionInteractionTest.theSelectedOptionIsAnnouncedAsSelected`。
- **教训**：验证无障碍别猜属性名 —— 先 dump 一次看框架到底投影成什么（`checked` vs `selected` vs
  `content-desc`），再写判据。滑块那条（标签落在兄弟节点）仍然是两站，未解决。

**0.0.0.269 · 选项子页的「已选中」语义（Compose 有、真机投影没有）**
- 缺口：子页当前项只画了一个 `✓` 字符 —— 读屏不会把 "✓" 念成"已选中"。
- 改法：`SettingsV2Row` 增 `selected` 字段；`choiceSubSections` 给当前值打上；四套风格把
  `Modifier.semantics { selected = true }` 挂在行/卡的 modifier 上。
- 判据：`SettingsV2OptionInteractionTest.theSelectedOptionIsAnnouncedAsSelected`（`hasText("标准") and isSelected()`）。
- **真机未生效**：dump 里 `selected="true"` 计数为 **0**，而文字 `✓` 在。即
  **Compose 语义树里有（JVM 绿），uiautomator 投影里没有** —— 与滑块 label 同一类墙：
  我们加的语义挂在"组件外层"，被组件自己的合并节点吃掉了。
- **下一步（下轮）**：改用 `Modifier.selectable(selected = …, role = Role.RadioButton, onClick = …)`
  替掉"clickable + semantics"—— 这是 Compose 为单选行准备的正规 API，语义由它自己生成，
  不靠外层补丁。**在真机 dump 出现 `selected="true"` 之前，这条算未修好。**

**0.0.0.268 · 滑块补无障碍名字（行名挂到 Slider 上）**
- 缺口：V2 的滑块**没有可读名字** —— 读屏只念 "0.7"，不知道是哪一项。旧设置页为同一个问题写过
  `OfficialSliderAccessibilityTest`，V2 重写时漏了。
- 修法：`SettingsSlider` 增 `label` 参数，挂在 **`Slider` 自己的 modifier** 上（`contentDescription = row.title`），
  四套风格都传 `row.title`。判据 `SettingsV2SliderWriteTest.theTemperatureSliderCarriesItsRowTitleAsContentDescription`
  （先红后绿：`expected:<[温度]> but was:<[]>`）。
- **真机 a11y 树的诚实结论**：名字落在**另一个同尺寸的 `android.view.View`** 上，
  `android.widget.SeekBar` 节点自己的 `content-desc` 仍是空 —— 读屏是"先念温度、再念 0.7"两站，不是一站。
  试过包一层 `semantics(mergeDescendants = true)` 想把它们并起来，**真机仍不合并**
  （Slider 内部语义节点不会被父层吸收），已回退。要真正一站，需要官方 Slider 暴露 label 参数，
  当前组件版本没有。

**0.0.0.267 · 风格选择器换成官方 Card（最后几处手搓件之一）**
- 目标里写着"禁止手搓仿真件"，而选择器的每一行原来是 `background + clickable` 手搓表面。
  现在换成官方 `Card(onClick = …)`：按压反馈、涟漪、正确语义（读屏念成按钮）都是官方给的，
  不再是仿的。
- 外层全屏遮罩保留（它只是 scrim + 点空白关闭，不是仿某个组件）。
- **试过又回退**：给选择器的项包 `CircleFit` 反而更糟 —— 卡片被横向收窄，副标题更早被截
  （第一项从「官方卡片，一屏一到两」变成「官方卡片，一屏一到」）。遮罩是瞬态界面，圆弧切边可接受。
  回退后截图哈希与加 CircleFit 之前**完全相同**（`70ffad00…`），证明干净回退。

**0.0.0.266 追加 · 动效帧级证据（五套已收口）**
- 真机抽帧不可行：`screencap` 单次 469–555ms > 入场动画 200–300ms；这台机器无 ffmpeg，
  `screenrecord` 抽不出帧。改用 Compose 测试时钟 40ms 采样。
- 实测表（M3_LIST）：40ms 时第一行 3.4px、第二行 **0.0px**；80ms 第二行 4.5px；200ms 后两行都在 **8.0px**
  （= enterSlide 4dp × density 2.0）。断言：40ms 第二行为 0、位移单调不减、终态相等。
- **五套已全量覆盖（⑤ 收口）**：M3_CARD/ARC 在 `stagger+10ms` 时第二行仍为 0；SQUARE（stagger=0）
  两行每个采样点相等；TERMINAL（enterSlide=0dp）全程为 0。明细表见 `docs/UI-EVIDENCE.md`。

**0.0.0.266 · 选项子页返回后滚回原行（真机已验证）**
- 真机缺陷：在「安全策略」里选中「自动执行」后，列表被**弹回第一屏**「连得上」，
  用户得重新滚回去（0.0.0.265 手测：`security: STANDARD → EXPERT` 落库成功，但画面回到顶部）。
- 改法：`SettingsV2Screen` 记住父行 key，四套风格接 `scrollToKey` + `LaunchedEffect` 调
  `state.requestScrollToItem(flatRowIndex(sections, key))`；索引换算抽成纯函数 `flatRowIndex()`。
- 判据：`FlatRowIndexTest` 3 条（首行紧跟分区标题、标题占一项、找不到返回 -1）。
- **真机已验证（2026-11-26 03:19）**：小步滑动到「安全策略」→ 点开 → 选「严格确认」→ 返回后列表
  **仍停在该行**（`AFTER: MCP | 安全策略 | 严格确认 | 特权执行`），不再弹回「连得上」；
  `security: STANDARD → NOVICE` 同时落库。证据图 `docs/device/v2five/circle/restore-after-select-circle.png`。
  **教训**：`input swipe` 一次滑太远会和 snapFling 打架、连滑七八次都停不到目标行；
  改成"每滑 150px 就 dump 一次、命中即停"（这次第 10 步命中）才稳定。

**0.0.0.265 · 滑块行不再算"可点行"；滑块可用性仍未验证（上一轮的结论已作废）**
- 落下的修正：`isActionable()` 去掉 `Slider` —— 整行不再挂 clickable/涟漪（语义正确，也少一个"提前消费 down"的来源）；
  M3_CARD 的滑块行用不可点 `Card`。判据 `SettingsV2WritableTest.temperatureIsASliderAndTheHostWritesItBack` 增一条。
- **上一轮的"根因未定"结论作废，原因是我用错了仪器**：`proguard-rules.pro` 里有
  `-assumenosideeffects class android.util.Log` —— **release 构建会把所有 `Log.d` 整个删掉**，
  所以"onSliderChange 一次都没打日志"根本不是证据。诊断必须用 `println`（不会被 R8 删）。
- 换 `println` 重测：指针事件**确实到达 Slider**（`PointerEventPass.Initial` 里 `consumed=false`，
  `Main` 里 `consumed=true`）—— 即"按下"是被 Slider 自己的内部手势吃掉的，但 `onValueChange` 没触发。
- 用干净构建（无探针）做对照：`adb input swipe` 有时把 1.4 改成 0、有时完全不动，**连方向都不一致**
  （左→右的拖拽把值变成 0）。结论：**adb 注入不是可靠仪器**，不能拿它判定滑块可用性。
- **滑块到底能不能拖：未验证。** 需要人手在表上拖一次（或用 `injectEvents` 发完整 MotionEvent 序列）。
  在此之前不要写"滑块已可用"。
- **JVM 手势注入这条路也堵死了（实测，别再试）**：在 Robolectric 里对 Wear `Slider` 做
  `performTouchInput { swipeRight() }` / `down+moveBy+up`，**连"裸滑块"（Box + SettingsSlider、
  没有列表/卡片/收边）都不动**，`steps=0` 与 `steps=14` 都一样。所以 Compose 测试的触摸注入
  不能当滑块判据；两条这类用例已删，只保留 `SetProgress` 的写回判据。
  结论：这个控件的拖动**只能真人验**，自动化无解（至少当前工具集里）。

**0.0.0.264 · 圆屏收边接到 M3_LIST / SQUARE（分区标题不再被圆弧切字）**
- 上一轮用圆图当场发现：`M3_LIST` 的「连得上」左侧缺一块 —— y=100 处圆内可见区从 **x≈42** 起，
  而行内边距只有 12dp=**24px**。`M3_CARD` 早就有 `CircleFit`，这两个列表风格没有。
- 现在：M3_LIST / SQUARE 的**每个 item（分区标题 + 行）**各自包 `CircleFit`，按该项竖直中心算弦长内缩；
  不是全局 padding（全局 padding 只能固定内缩，滚到中间就浪费面积）。
- ARC 明确**不包**：贴边卡是这套的形态，包了就不是贴边；它的文字另有 26dp 安全边距（架构守卫反向断言）。
- 新判据：`CircleFitMathTest` 5 条（正中内缩 0、y=100 处 = 233−√(233²−133²)、单调、
  上下对称、圆外退化为半径）；架构守卫 `listStylesFitTheCircleInsteadOfLettingTheArcCutThem`。

**0.0.0.263 · 温度改滑块（数值项不再开子菜单）+ 圆形看图接进工具**
- 用户原话："很多数值的拿那玩意（滑块）不就行了。为什么要再整个子菜单？"
  温度原先点开是 0.0/0.3/…/2.0 的选项表，**而且 1.6 与 2.0 超出应用上限**（控制台阈值就是 0..1.5）。
- 现在：温度行尾就是官方 `Slider`，区间与量化复用既有 `SettingsValueMath`（0..1.5、0.1 一档、14 个中间台阶），
  落库前 `quantizeTemperature()`。实值越界会被 `coerceIn` 夹回上界（不给 Slider 传越界 value）。
- 判据 `SettingsV2WritableTest.temperatureIsASliderAndTheHostWritesItBack`（4 条断言 + Host 三行窗口守卫）；
  原先拿「温度」当选项样本的交互测试改用「安全策略」。
- **第二轮提醒（同一件事被说过两次）**：看截图**必须先裁圆**（`python docs/tools/circle-shot.py`，
  方图四角在物理屏上不存在）。现已接进 `style-shots-v2.mjs`：截完自动输出 `docs/device/v2five/circle/`，
  失败会打 WARN（不是静默跳过）。
- **滑块行改成两行**：第一行标题/副标题 + 当前值，第二行整宽官方 `Slider`。塞在行尾（104dp）时
  176dp 卡片里的标题被挤成「温…」、副标题「越…」（真机截图）。四套 Material 风格同步改。
- **圆形图当场查出一个新缺陷（下一轮第一件事）**：`M3_LIST` 的分区标题「连得上」左侧被圆弧切掉半个字。
  实数：该行 y≈84..123，y=100 处圆内可见区从 **x≈42** 起，而行内边距只有 12dp=**24px**。
  M3_CARD 有 `CircleFit` 按弦长收边，M3_LIST / SQUARE 没有 —— 需要按行 y 算弦长内缩（不是全局 padding）。

**0.0.0.262 · V2 补回右缘位置指示器（ScrollIndicator）**
- 四套列表/卡片风格接官方 `ScrollIndicator(state = TransformingLazyColumnState)`（1.7.1 确有该重载，
  `javap` 实测签名，不是把 `ScalingLazyListState` 硬塞）。`M3_CARD` / `ARC` 原先没有 Box 容器，
  各包了一层（列表仍占满全屏，Box 只为对齐）。
- **TERMINAL 明确不接**：它自己有 `▓/░` ASCII 滚动条，两套刻度会打架。
- 判据：`SettingsV2ArchitectureGuardTest.everyStyleButTerminalWiresTheOfficialScrollIndicator`
  （真实调用 `ScrollIndicator(state =` 才算接线，注释里提到不算）。
- **像素判据（新工具）** `docs/tools/indicator-probe.py`：只取 `x∈[440,466]` 竖带（卡片右缘止于 437、
  行值右对齐止于 425，这条带里除指示器没别的东西），阈值 150（拇指实测峰值亮度 198；第一版用 200 得到
  "0 个亮像素"，是阈值定高了）。**实测：列表顶部拇指中心 y=208.5，滚到真底 y=288.5，位移 +80.0px**；
  到底后再滑一次位移 **0.0px**（既证明到底，也证明探针能报 0，不是恒真判据）。
- **顺带修一处挤字**：SQUARE / M3_LIST 的行值右沿到 x=440，与指示器（x=445..459）只差 5px，
  读起来像粘在一起。两套的右内边距 12dp → 20dp，让出 16px 车道。
- **测量工具修正（比功能更重要）**：`style-shots-v2.mjs` 原来的哈希是**整屏**的，而 0.0.0.261 起
  顶部有曲面时钟 —— 同一份代码在 10:55 与 12:57 会得到不同哈希，跨版本对比直接失效
  （实测 M3_CARD 源码没动，整屏哈希从 `480b72e5` 变 `6d5ba611`）。现在改由 `docs/tools/png-region.mjs`
  只对 **y≥60** 的行算 sha256（钟带在 y=20..57）。**验证**：两次运行相隔 75 秒（时钟跨分钟），
  五个哈希完全相同。**0.0.0.262 的新口径哈希**：M3_CARD `3052a49db380` / M3_LIST `6b1405ae84ac` /
  ARC `78b80feddd5f` / SQUARE `bf31647f1317` / TERMINAL `f7b6b16a7354`（终端随 banner 版本号变，已知）。

**0.0.0.261 · V2 补回顶部钟带（曲面时钟）**
- 事实：V2 是整页重写，重写时把旧设置页的 `TimeText` **整层漏掉**，头两版真机首屏顶部是一条空黑带
  （466×466 实测 y=0..48 无任何语义节点）。官方 Wear 每页都有这条钟带。
- 改法：`SettingsV2Screen` 里补「顶部渐隐 + 官方 `TimeText`」显式叠层（**不传 `ScreenScaffold` 的 timeText 槽**，
  那个槽只登记不绘制，没有 `AppScaffold` 就永远不画）。四套列表/卡片风格生效。
- **TERMINAL 明确不放钟**：它顶部是 `wristagent` banner + 状态栏，两者在同一条 y 轴上，距离不足 1dp。
  这条排除写进了守卫用例，防止以后被当成漏做再撞一次。
- 判据 `SettingsV2ClockChromeTest` 5 条（四套各一条 + 终端排除一条）。**变异验证**：
  把钟带条件改成 `false` → 4 条红（`component with TestTag = 'settings-v2-clock' is not displayed`）。
- **判据边界**：Robolectric 下 `TimeText` 产出的文本节点是空的（语义树里 5×18px 无 `Text` 属性），
  所以 JVM 只钉「存在 + 贴顶 + 水平居中」，时间**真的显示出来**这点只由真机截图负责。
- **仍未做**：V2 五套都还没有 `ScrollIndicator`（右缘位置指示器）——它要拿到各风格内部的列表 state，
  与时钟不是同一个工作量级，留下一轮。
- **同轮查出：`release-check` 的「四分区按序」一直是假绿**。它用 `crown()` 把 REL_WHEEL 注进
  `/dev/input/event0`，而 event0 是 `qpnp_pon`（电源键）；本机带 REL_WHEEL 的是 event1（`slate-spi`）。
  `RotaryBus.kt` 自己就记着"注入 REL_WHEEL 后 onRotaryScrollEvent 一行日志都没有"。
  该判据以前能过，是因为**存档风格恰好是 TERMINAL**（36px 字格一屏放得下四个分区），根本没滚过。
  已改为手指滑动（判据本身没放松），本次 9/9 通过，收集顺序 `连得上 → 让它能做事 → 让它听懂我 → 让它答得好`。
- **表冠现状（诚实版）**：四套风格走 `TransformingLazyColumn`，其 `rotaryScrollableBehavior`
  默认非 null（源码 `TransformingLazyColumn.kt` L97 `= RotaryScrollableDefaults.behavior(state)`），
  真机 dump 里列表节点 `focused="true" scrollable="true"`、且五套都没把该参数传成 null。
  但**注入 REL_WHEEL 不产生滚动**（内核层 `getevent` 能看到事件、应用不动），
  所以"物理转表冠能不能滚"仍未验证 —— 只能靠人手动转一次。


**0.0.0.137 · S4 数值条达标（真机）\n- `SettingsSlotRow` 新增 `belowContent`（标签下方、整行宽）；终端档滑杆行用它画数值条。\n- 同时删掉一个**重复的 trailing 分支** —— 它先 return，导致 0.0.0.136 那次"改成 belowContent 却看不出变化"。\n- 真机截图确认：`> 体检探测超时 / 每次探测最多等多久 / [■□□□□□] 22%` 三行，数值条单行不折。\n\n**0.0.0.136 · S4：终端档页面背景换成近黑（#0B0F0C）\n- `SettingsShared` 两处页面根背景改为按风格：终端档用 `TerminalPalette.Background`，其余仍用全局 `Wear.Palette.Bg`。\n- 这是终端档第一次在**屏幕上可见**的整体差异（此前是文字与人造控件级）。\n- **未验证**：真机截图仍未拍（会话上下文所限）。\n\n**0.0.0.135 · S4：`TerminalLoadingLine` 组件 + 时钟判据（光标真的在闪）\n- 新组件 `stylekit/TerminalLoadingLine.kt`：`> 正在思考…█`，600ms 相位（只两态，不逐帧）。\n- 判据用 `mainClock.autoAdvance=false` + `advanceTimeBy(620)`：断言 `█` → 空格 → `█`，不靠真机数帧。\n- **仍未接进聊天页**：接线方案见 `docs/UI-REBUILD-PLAN.md` §3.6.1。\n\n**0.0.0.134 · S4：方块光标 + 命令行加载行（纯函数 + 判据）\n- `TerminalText.cursor(phaseMs, periodMs=600)`：前半周期 `█`、后半周期空格；负相位按 0。\n- `TerminalText.loadingLine(label, phaseMs)`：`> 正在思考…█`（命令行式加载，不转圈）。\n- 判据 2 条：600ms 周期边界（0/599/600/1199/1200）、加载行两种相位。\n- **接线未做**：还没有哪个界面把它画出来（下一项）。\n\n**0.0.0.133 · S4：数值条接线补上页级判据（上一轮的"未验证"消掉）\n- 新增测试工具 `collectPageTexts(steps=24)`：整页滚动扫描、收集出现过的全部语义文本；\n  控件藏在懒列表深处时不再断言为 0（这是之前两次踩坑的根因）。\n- `TerminalPrefixRobolectricTest` 增第三条：终端档渲染外观页并整页扫描，必须出现 `[■`/`[□` 文本 → **通过**。\n\n**0.0.0.132 · S4：滑杆行接线数值条（终端档）\n- `SettingsSliderRow` 在终端档直接渲染 `SettingsSlotRow(trailing = valueBar(...))`，等宽终端绿，不再画滑杆。\n- **未验证**：页级 JVM 断言没写成（外观页滑杆在懒列表下方，需要滚动才能命中；我加的滚动版用例编译不过，已回退），\n  目前只有 `valueBar` 的 4 条纯函数判据。真机截图也没有。\n\n**0.0.0.131 · S4：终端数值条 `[■■■■□□□□] 50%`\n- `TerminalText.valueBar(value, start, end, cells=8)`：8 格、四舍五入到最近格、百分比取整；\n  越界值夹取，区间配错（下界≥上界）按 0% 且不抛异常。\n- 两条判据：三个锚点（0/50/100%）与非 0 起点；越界与坏区间。\n- **渲染接线未做**：滑杆行还没换成数值条（下一步）。\n\n**0.0.0.130 · S4：终端开关改为 [ ON ] / [ OFF ] 文本\n- `SettingsSwitchRow` 在终端档渲染等宽 `[ ON ]`/`[ OFF ]`（终端绿），不再用胶囊开关。\n- `TerminalPrefixRobolectricTest` 增一条判据：终端档渲染语音页必须出现文本开关。\n\n**0.0.0.129 · S4 接线完成：终端档动作行 `> ` 前缀 + 绿字（选项行不加）\n- `SettingsSlotRow` 新增 `plainLabel`；终端档且非选项行时：标题加 `> `（选中 `>> `）、颜色换 `TerminalPalette.Foreground`。\n- `SettingsRadioRow` 传 `plainLabel = true`（选项行保持原文，避免按文本找风格名失败的老坑）。\n- 新增 `TerminalPrefixRobolectricTest`：终端档渲染「语音与唤醒」，断言页面上确实出现 `> ` 前缀。\n\n**0.0.0.128 · S4：终端配色唯一真源 + 对比度判据\n- 新增 `stylekit/TerminalPalette.kt`：前景 `#3BFF9A` / 底 `#0B0F0C` / 分隔 `#123322` / 光标=前景；\n  `isTerminal(style)` 是"是不是终端档"的唯一判定。\n- `TerminalPaletteTest` 3 条：三色与规格一致、只有 TERMINAL 命中、前景/底对比度 ≥ 7（实测通过）。\n- 渲染接线（绿字/前缀/文本开关/数值条/光标）留 S4 后续轮次。\n\n**0.0.0.127 · S3 收尾：方块卡用 JVM 几何判据钉住（不再靠 adb 摸索）\n- 新增 `GoogleCardGranularityTest`：渲染「语音与唤醒」页（含开关行），一路下滑收集可点节点宽度，\n  断言同时存在 **176dp 长卡** 与 **88dp 方块卡**，且方块卡宽高相等（正方形）。\n- 前两轮 adb 截图一直没找到开关行；这类几何问题本就该由 JVM 判据回答。\n\n**0.0.0.126 · S3：开关行「小方块卡」（88dp）\n- `SettingsSlotRow`/`SettingsCardRow` 加 `squareCard`；CARD_EACH 档开关行走 88dp 方块卡，标签转 contentDescription。\n- **未验证**：没截到含开关行的页面，88dp 方块卡的实机观感待补；宽度上限仍 352px、8/8 通过。\n\n**0.0.0.125 · S3：GOOGLE_CARD 的"一行一张卡"修好了\n- 病因：`SettingsBalloonGroup` 对 CARD_EACH 也套了外层组卡 → 行卡 + 同圆角大卡 = 肉眼一张大卡。\n- 修法：外层只在 `CARD_GROUP` 时套卡。真机量测：长段采样行 402 → 148，出现卡间空隙 65/101px，卡宽上限仍 352px。\n\n**0.0.0.124 · 卡片边缘缩放真的做了（0.92，不再是空操作）\n- `CardEdgeZoom.MinScale` 1.00f → **0.92f**：以前恒等于 1 = 只有淡出，用户明确要求"要真做"。\n- 两条守卫同步改成真正的不变量：`SettingsCardEdgeZoomTest` 钉下限 0.92 / 屏心 1.0 / 单调收缩且不越界；\n  `SettingsDotRuleTest` 钉"必须是 0.92"且"两轴同值（禁止横向形变）"。\n\n**0.0.0.123 · S2：方角与终端的发丝线分开\n- 方角档分隔线改成"缩进 + 半像素"（与文字左缘对齐），终端保持通栏 1dp。\n- 新增守卫 `SettingsHairlineStyleTest`：钉住分支仍按 `usesMonospace` 分流。\n- **未验证**：本轮没拿到 SQUARE 真机截图（进设置页的手势被聊天页滚动吃掉，抓到的是聊天页，已删除）。\n\n**0.0.0.122 · S1：气泡档自己的留白（组内上下 4dp → 8dp）\n- `SettingsBalloonGroup` 的 CARD_GROUP 分支 `contentPadding.vertical = 8.dp`（只有 BALLOON 走这条分支）。\n- 真机 0.0.0.122 量测：卡片宽度 **352px（=176dp×2.0）**，81 行采样 min=median=max=352 —— 同宽约束仍然成立。\n\n**0.0.0.121 · S1：卡片圆角按风格给值（十套不再共用 24dp）\n- `SettingsStyleSpec.cardRadiusDp`：气泡 32 / 方角 0 / 终端 0 / 手帐 6 / 霓虹 24 / 磨砂·大卡片·官方 26 / 弧列 28。\n- `settingsCardRowShape()` 读表（原来写死 `Wear.Radius.Card`=24dp，气泡和方角长得一样）。\n- 新增守卫 `everyStyleHasItsOwnCardCornerRadius`：钉死关键值 + 十套里至少四种不同圆角。\n\n**0.0.0.120 · S1：官方滑杆无障碍修好 + BALLOON 切官方件**
- `OfficialSliderRow`：语义挂在**官方 `Slider` 自己的 modifier** 上（`Modifier.semantics { contentDescription = label }`）。
  先试过"外层 Box + mergeDescendants"—— **不行**：合并只搬属性，`SetProgress` 是**动作**，留在子节点，
  父节点实测仍然没有它。
- 新增 `OfficialSliderAccessibilityTest` 2 条：同一节点同时有标签 + `SetProgress` + `ProgressBarRangeInfo`；
  且 `SetProgress` 真的把值传出去（0.8f）。
- BALLOON 槽位切官方：`toggle = OFFICIAL_SWITCH_BUTTON`、`slider = OFFICIAL_SEGMENTED`、`radio = OFFICIAL_RADIO_BUTTON`。
  这同时补上了 `M3_LIST` / `M3_TRANSFORM` 一直存在但**从未被测试覆盖**的滑杆无障碍缺口。
- 基线 1412 → **1414 条 / 220 套件**。

**0.0.0.119 · 磁滑定性 + 参数修对（`snapOffset` 不是行距）**
- 新增 `SnapFlingReachTest`（Robolectric + `swipeUp()`）：同一段手势跑"吸附 / 不吸附"两组，
  读 `ScalingLazyListState.centerItemScrollOffset`。
  **实测：`snapOffset = 72.dp` → centerOffset = -4px；`snapOffset = 0.dp`（默认）→ centerOffset = 0**。
- 结论：官方 `snapFlingBehavior(state)` 吸附的是"某一项正好居中"，`snapOffset` 是**相对屏心的锚点偏移**。
  0.0.0.118 把行距当节距传进去，等于给吸附网格加了 72dp 偏移 —— 这就是真机三轮量不出来的原因。
- 改动：两条列表都改成 `snapFlingBehavior(state)`；`StyleMotion` 删除 `snapPitchDp`（概念错误），
  只保留 `snapToRows` 开关；终端档仍走连续滚动。
- 真机复核（`build-logs/snap-probe4.ps1`，BALLOON，5 次快甩后"离屏心最近的文本节点"偏移）：
  `28, 62, 62, 62, 62` px —— 收敛到一个稳定落点（文本节点不等于卡片中心，所以不是 0）。
  **诚实标注**：真机指标只证明"落点稳定"，精确居中由 JVM 测试证明。

**0.0.0.118 · S1：逐行动效改为按风格读表；磁滑接线（实测未生效）**
- `SettingsRowStagger.kt` 不再用写死的 4dp/40ms/140ms：入场位移、时长、错峰、退场位移与时长、
  入场缩放全部读 `StyleMotions.current`；入场缩放两轴同值（不产生横向形变）。
- 磁滑：`ScalingLazyColumn` 与 `TransformingLazyColumn` 都换成官方
  `*Defaults.snapFlingBehavior(state, snapOffset = 该风格节距)`；`StyleMotion` 新增 `snapPitchDp`
  （36..120 校验），TERMINAL 仍走连续衰减。
- **实测结论（重要）**：BALLOON（snap 开、节距 72dp=144px）与 TERMINAL（snap 关）做同样的
  100px 慢拖，锚点位移分别是 **-70px / -69px** —— 两者没有差别，说明吸附**没有生效**。
  慢拖末速接近 0，可能根本没进入 `performFling`；也可能是自定义 `onRotaryScrollEvent` +
  外层手势包装吃掉了这条路径。**未定论，下一步先定位**，不要声称"磁滑已完成"。
- 表冠吸附同样未做：rotary 走自建 `dispatchRawDelta`，没接 `HighResSnapRotaryScrollableBehavior`。
- 复核脚本：`build-logs/snap-probe2.ps1`（锚点前后位移对比）。

**0.0.0.117 · UI 重构 S0：十套风格入册 + 动效参数表**
- 用户改口：不是六套，而是 **十套互相独立**。新增四套自研风格：
  `NEON` 霓虹（发光描边）、`PAPER` 手帐（纸色无卡）、`GLASS` 磨砂玻璃（半透明卡）、`ARC` 弧列（沿圆弧排布）。
  前三套仍是 Google 系（`GOOGLE_CARD` / `M3_LIST` / `M3_TRANSFORM`），必须严格用官方组件。
- `SettingsStyle` 枚举 6 → 10；`specOf()` 十套全给值；中英文字符串各补 8 条。
- 新增 `stylekit/StyleMotion.kt`：入场/退场位移、时长、错峰、磁滑开关、贴边缩放与透明度**按风格分别给值**，
  并带 `init` 区间校验（时长 60..600ms、错峰 0..120、缩放 0.75..1）。
- 新增 `StyleMotionTest` 4 条：十套参数互不相同；终端不吸附其余吸附；官方两套不加额外位移；
  贴边缩放**只有 ARC/TERMINAL 允许为 1**（这条直接钉死 0.0.0.113 审查发现"缩放是空操作"那类问题）。
- 顺带修：`SettingsStylePolicyTest` / `SettingsStyleConsistencyGuardTest` / `SettingsStyleTest` 同步到十套。
- **一处真实回归**：新增的霓虹中文副标题里"强调色"含「强」字，把 `SettingsAppearanceDeepRobolectricTest`
  里按「强」滚动的触觉用例带偏（`scrollTo` 用 substring 匹配 → 滚到风格列表去了）。改文案后恢复绿。
- 计划与分工见 `docs/UI-REBUILD-PLAN.md`：S1 BALLOON → S2 SQUARE → S3 GOOGLE_CARD → S4 TERMINAL →
  S5 M3_LIST → S6 M3_TRANSFORM → S7 十套统一回归。

**0.0.0.116 · 控制台"先收后判"漏洞 + 非流式响应体封顶**
- **控制台 411 闸门**（0.0.0.113 审查，高）：没有 `Content-Length` 或用了 `Transfer-Encoding: chunked` 时，
  NanoHTTPD 会先把整段 body 物化成字符串再交给 `handle` —— 64K 闸门来不及生效，而且这一步发生在
  **token 校验之前**：局域网里任何未鉴权主机都能让手表把任意大 body 读进内存。现在这类请求直接回 411，不做"先收再判"。
  回归 `ConsoleServerTest.aChunkedBodyWithoutContentLengthIsRejectedBeforeItIsRead`（裸 socket 只发头不发 body）。
  **变异验证**：关掉闸门 → 服务端读完空 body 后回 **401**（正是"先收后判"的证据）。
- **非流式响应体封顶**（0.0.0.113 审查，高）：以前把整段响应无上限读进 `StringBuilder`，随后 `JSONObject`
  再复制一份 → 大响应在手表堆上直接 OOM。现在按 `MAX_RESPONSE_CHARS = 4M` 封顶，超限中止并如实报错，
  不把半截 JSON 交给解析器；读取放进 `finally` 关闭，循环里也检查取消。
- **本轮未做**：`ProcessExec` 超时只 `destroy()` 直接子进程、不杀进程组的孙进程。这条需要拿子进程 pid
  （Android 没有 `ProcessHandle`），要么改 `sh -c 'exec …'` 语义、要么用 `setsid` + 组 kill —— 属设计选择，
  不半修。已在审查表留档。

**0.0.0.115 · 三条「永远绿」的守卫改成真判据（第 5 路测试质量审查）**
- `SettingsRowCompositionTest`：`substringAfter("fun section(")` 配 `substringBefore("fun standaloneRow")`，
  而 standaloneRow 在 **282 行**、section 在 293 行 —— 终点锚在起点之前，切片占全文 **85%**，
  断言退化成"整个文件里出现过 SECTION"。改用 `TestSlices.slice` + 断言切片里 SECTION **恰好一处**。
  **变异验证**：把 section() 的 kind 改成 CARD_ROW，立刻红（`expected:<1> but was:<0>`）。
- `SettingsRowStaggerStateTest`：`substring(0, closeCall).contains("withFrameNanos")` 被第 14 行的
  `import …withFrameNanos` 满足 —— 两处真实调用全删掉照样绿。改成按**调用形态**计数（`\n\s*withFrameNanos\s*\{`）。
  **变异验证**：删掉一处调用，立刻红（"实际调用 1 处"）。
- `SettingsCurveMathTest`：`assertEquals(above, below)` 两个表达式逐字符相同（纯函数同参数同结果），
  数学上恒成立。改成跨边界 ±0.5dp 取样判连续性 + 反证"越远离屏心越窄"。
- 顺带：`AgentToolHonestyTest` 的 `contains("22")` 判据在 22:00 会误报，改成断言输出里没有
  `temperature` / `weather` 字段。
- **CI 修复**（用户反馈"每次提交都收到报错邮件"）：`Android CI` 每次 push 都失败，失败点在
  `android-actions/setup-android@v3`（下 cmdline-tools 挂掉，后续步骤全 skipped）→ GitHub 给作者发失败邮件。
  去掉该 action 改用镜像自带 SDK；同时把 robolectric 的 offline 属性改成"目录存在才设"
  （CI 没有 D 盘，写死会让所有 Robolectric 用例红）。**实测 GitHub API：f4f5b3e 的 run 已 `success`。**
- **发布自检「四分区按序」修了三次**：初版只判"四个都找到"（反序 8/8，假绿）→ 第二版比同屏 y
  （这页标题之间隔 4~8 行，永不同屏，判据不可满足）→ 现在"滚到端点 + 反方向连续扫描 + 顺序等于规范顺序或
  其精确倒序"。实机 0.0.0.115 **8/8**，证据行注明"自底向上，倒序读取，正常"。

**0.0.0.114 · 整十仪式补做 + 审查里 10 项确定成立的缺陷**
- 5 路子智能体并行只读审查（设置 UI / 代理主循环 / 网络与 MCP / 特权与安全 / 测试质量），
  逐条复核后修了 10 项，处置表在 `docs/REVIEW-0.0.0.113.md`。
- 有回归 + 变异验证的 5 项：
  ① `McpJson` 无限深递归 → `MAX_DEPTH=32`（远端 `[[[[…` 会 `StackOverflowError`，Error 不是 Exception，进程直接崩）；
  ② `RootSession` 的 `$?` 被 `printf` 覆盖 → **所有 root 命令 exit_code 恒 0**，失败命令被当成改成功；
  ③ `RootSession` 输出无上限（最热路径反而没封顶）→ 256K；
  ④ `ShellPolicy.canonicalPath` 把 `)`/反引号/`..` 一起吃成路径 → `echo $(rm -rf /data)` 判 RISKY（可永久免审批）；
  ⑤ `rm$IFS-rf$IFS/data` 绕过关键词 → 命中 `${IFS}`/`$@` 一律按破坏性。
- 代码级修复（无回归）：取消重试循环先判 `isCancelled`；取消补回执按 id 去重（防同一 `tool_call_id` 两条回执 → 400）；
  工具胶囊不再编造「22℃ · 晴朗」；大卡片档补回 `selected` + `Role.RadioButton` 语义；子页下滑退页在浮层打开时禁用。
- **未验证**：取消路径 / 孤儿进程类修复无法在现有测试基建里稳定复现，只有代码级修改。

**0.0.0.113 · `abort()` 现在能断掉所有在途请求（不再是单槽位）**
- `McpHttpTransport.active` 从**单个槽位**改成**并发集合**。同一个 client 会并发发请求
  （`ensureFresh` 后台刷新 + `callTool`）：后开的连接覆盖前者 → `abort()` 断错连接；
  先结束者的 `finally` 又会把仍在途的连接清空 → 此后 `abort()` 变空操作、取消失效只能等读超时。
- 回归 `McpTransportAbortTest`：假服务器把 `tools/call` 拖 10 秒，两条请求都进在途后 `abort()`，
  断言 **两条都失败**、且 5 秒内返回。**变异验证**：把 `abort()` 改回"只断最后一条"，
  用例立刻红（`expected:<2> but was:<1>`）。

**0.0.0.112 · 把上一轮"改了没测"的 MCP 修复补上回归**
- `McpToolBinding` 新增 `callToolOverride` 接缝（默认 null = 真打远端）：上一轮试了三种办法都造不出
  "传输层抛异常"，因为它们全被假服务器映射成"工具自报失败"。有了接缝，测试可以直接注入一个必抛的实现。
- 新回归 `aFailedCallDoesNotHideTheWholeRemoteCatalog`：注入 `McpTransportException("timeout")` 后
  ①回执是 `status=error` / `error_type=mcp_timeout`；②**清单仍是 3 条**；③`lastError` 有值；④工具定义仍是 3 条。
  **变异验证**：把异常分支改回清空 `tools`，用例立刻红（`expected:<3> but was:<0>`）。
- 顺带确认一个约定：MCP 回执用 `output` 里的 `status/error_type` 表达失败，**不设** `ToolResult.isError`
  （与内置工具一致，已有用例钉着）。

**0.0.0.111 · 一次 MCP 工具调用失败不再清空整份远端清单**
- `McpToolBinding.toolResult` 的异常分支以前连 `tools` 一起清空 + 锁 `retryAtMs` 15 秒 ——
  某条工具超时就会把**整份远端工具清单从模型视野里拿走 15 秒**，而兄弟调用可能还在跑。
  现在只记 `lastError` 并安排重试，清单保持可用；会话仍丢弃（传输可能已坏）。
- **没有单测**：试了三种制造传输失败的办法（停服务 / 读超时 / `failCallWithRpcError`），
  现有假服务器都会把失败映射成"工具级 isError"，走不到这个异常分支。
  诚实记录：这条属于"改了但未验证"。

**0.0.0.110 · 「卡片不重叠」也搬进 JVM 判据**
- `SettingsCardWidthRobolectricTest` 加第二条：六套风格各渲染一次，取所有可点节点，**同宽且区间相交**的成对比较，
  失败条件是「相交但谁都不包含对方」（父卡包含子行是正常结构，不算重叠）。
- **活性证明**：断言"至少发生过一次同宽且相交的比较"——否则一个可点节点都没有时这条会假绿。
- 实测六套全部通过；这条与 0.0.0.109 的宽度判据合起来，把用户定的「卡片同宽不重叠」硬约束变成了
  每次跑单测都会验的判据。

**0.0.0.109 · 子页 hero 卡原来是 216dp（破「所有卡同宽」硬约束）**
- 新增 JVM 判据 `SettingsCardWidthRobolectricTest`：六套风格各渲染一次，量**每个可点节点的宽度**，
  断言「没有节点比 176dp 基准更宽」且「至少有一个节点正好等于基准」（否则一个可点节点都没有时会假绿）。
- 它**第一次跑就抓到真缺陷**：GOOGLE_CARD 档里有节点 216px 宽 —— 子页 hero 卡躺在一个 `fillMaxWidth` 的 Box 里，
  在 233dp 屏上就是 216dp，比同页所有组卡宽 40dp，直接破了用户定的「所有卡片同宽」。
- 修法：hero 外层再套一层 `Modifier.width(SettingsContentWidth)`。修后六套全部通过。

**0.0.0.108 · 网络层两处静默失败（模型清单拼错 / SSE 兜底）**
- **`/v1/v1/models`**（0.0.0.100 审查）：旧实现一律 `$base/v1/models` —— Base URL 填成 OpenAI 风格
  `https://api.openai.com/v1` 时拼成 `/v1/v1/models` → 404 → 模型清单恒空，且被 `-1L to emptyList()` 静默吞掉。
  现在抽出 `modelsUrl()`：已带 `/v1` 就不再叠、已是 `/models` 就原样。顺带补 `disconnect()` 与 errorStream 关闭。
  回归 `ModelsUrlTest` 4 条。
- **整段 JSON 被当 SSE 读**（0.0.0.100 审查）：网关忽略 `Accept: text/event-stream`、直接回 200 + 一整段 JSON 时，
  每一行都不以 `data:` 开头，累加器一个字都收不到 —— 界面表现是「模型回了空消息」且**没有任何错误提示**。
  现在留一份原始文本，若一个事件都没解析出就按普通 chat completion 再解析一次（`parseWholeBodyEvents`）。
  回归 `SseWholeBodyFallbackTest` 3 条（正文 / 工具调用 / 垃圾输入不抛）。

**0.0.0.107 · Shizuku 绑定解绑 + 工具诚实性测试改成真调用**
- **Shizuku 悬挂绑定**（0.0.0.100 审查中危）：`bind()` 的 `suspendCancellableCoroutine` 没有
  `invokeOnCancellation` —— 绑定超时（`withTimeoutOrNull`）或取消后连接**永不解绑**，
  而且 `pendingConnection` 会被下一次 bind 覆盖，`release()` 只能解掉最后一个。
  现在取消时 `unbindUserService`；`onBindingDied` / `onNullBinding` 也顺手解绑。
- **`AgentToolHonestyTest` 三条自证式断言**（两次审查点名）：原来自己 `new Date()` 再断言格式、
  自己写常量再断言它等于自己、断言数据类存了构造参数 —— 一条都没调用被测代码。
  现在走 `AgentToolRegistry.executeTool`：时间必须与**当前分钟**一致、天气必须如实声明
  `unavailable_without_sensor_or_api`、空白关键词必须被真实入口挡下、非空关键词不许被误挡。
  这组测试必须跑 Robolectric（工具层用 `org.json`，纯 JVM 下是桩 → `optString` 返回 null 直接 NPE）。

**0.0.0.106 · 特权层会话回收 + 版本行守卫收紧**
- **`PrivilegeManager.release()` 漏回收**（0.0.0.100 审查中危）：以前只解 Shizuku 监听，
  `RootShell` 里那个常驻 `su` 进程与读线程**一次都不会关**（`RootShell.close()` 全仓无调用点），
  自建的 `scope` 也从不 cancel —— `SettingsScreen` / `ConsoleBridge` / `AgentDispatcher` 每 new 一个 Manager
  就留下一个常驻 su 进程 + 一条线程，反复进出设置页会累积授权弹窗。
  现在 `release()` 里 `rootShell.close()` + 只 cancel **自建**的 scope（构造参数改成 `externalScope: CoroutineScope? = null`，
  外部传入的归调用方管）。
- **版本行守卫收紧**：`ContextDocFreshnessGuardTest` 以前只在整篇里 `contains(版本号)` —— §0.0 写对、
  §0.5 停在上一个版本时照样绿。现在分别切 §0.0 与 §0.5 两段，且 **§0.5 只认「- 内部版」那一行**
  （那一段还含全部历史条目，放开会更松）。
  **变异验证**：把 §0.5 的版本行改回 `0.0.0.104`，用例立刻红；改回即绿。

**0.0.0.105 · 子进程输出封顶 + 最后三处裸切片**
- **输出无上限**（0.0.0.100 审查中危）：`ProcessExec.drain` 以前 `reader.readText()` 无上限灌 StringBuilder ——
  `logcat` / `dumpsys` 15 秒能产数十 MB，手表堆只有数百 MB，直接 OOM。现在每路输出按 **256K 字符**封顶，
  超出部分继续读干（不读干的话子进程会被管道写满卡住）但不再入内存。
  回归 `ProcessExecTest` 2 条；**变异验证**：换回 `readText()`，用例报「实际 614699 字符」立刻红。
- **三处裸切片补锚点**（0.0.0.100 审查）：新增 `TestSlices.slice(source, start, end)` ——
  先断言两个锚点存在、顺序正确、切片长度 < 全文一半，再返回。
  `SettingsDotRuleTest`（按下态底色）、`OnboardingPagerTest`（页脚/正文/页面/页码点四处）、
  `SettingsVisualGuardTest`（组标题）全部改走它。

**0.0.0.104 · 补上 0.0.0.103 欠的那条测试（假 su 进程）**
- 0.0.0.103 修了"超时卡死 root"但**没有测试**；本轮补 `FakeSuProcess`（`java.lang.Process` 的假实现）+
  `RootShellTimeoutTest` 2 条：超时后下一条命令仍能跑通、死会话会被丢弃重开。
- 假进程有三处刻意"像真的一样"的细节，否则测不出真问题：
  ① `read()` 覆盖 `read(byte[])` —— 默认实现会一直填满缓冲区，`readLine()` 永远返回不了；
  ② `InterruptedException` **吞掉继续等** —— 真管道读不响应 interrupt，否则 `future.cancel(true)` 会"意外生效"；
  ③ `survivesDestroy` —— 模拟"su 被杀但子孙进程仍握着管道"，这才是卡死的真成因。
- **变异验证**：把 `execute` 换回旧的常驻单线程池，这条用例立刻红（`超时之后 root 必须还能用：timeout after 400ms`）。

**0.0.0.103 · root 会话回收与协议加固（0.0.0.100 审查的三条高/中危）**
- **超时会永久卡死单线程池**：旧实现 `newSingleThreadExecutor` 常驻 + 超时 `future.cancel(true)`，
  而任务阻塞在 `readLine()`（管道读不响应 interrupt）→ 该线程永久占住池子，之后每条命令逐个 15s 超时，
  `isAvailable()` 恒 false，**root 静默降级到 DIRECT**。改成每条命令一个一次性线程；超时即杀进程
  （管道关闭 → 阻塞读立刻返回）后丢弃该线程。
- **死会话被永久复用**：读到 EOF 返回 `root shell closed` 后不清 `live` → su 被撤权/被杀一次后每条命令都是同一句失败。
  现在见到该标记就 `dispose`，下一条命令重新申请。
- **会话错位（两条真实坑）**：`RootShellProtocol.buildCommand` 现在 `</dev/null` 隔离 stdin
  （否则 `cat`/`read`/嵌套 `sh` 会吞掉**下一条命令**）、哨兵前先 `printf '\n'`
  （否则不带尾换行的输出会把哨兵粘成 `hitoken:0`，读循环卡到超时）。
  回归：`RootSessionTest.commandIsIsolatedFromStdinAndTheSentinelCannotStickToOutput`。
- **未覆盖**：`RootShell` 的会话回收没有单测（要伪造 `java.lang.Process`），本轮由编译 + 全量单测兜底。

**0.0.0.102 · MCP 三件收口（0.0.0.100 审查的高/中危）**
- **响应体无上限**（高）：`McpHttpTransport.readBody` 原来 `reader.readText()` 读完整个体 —— 端点回几百 MB
  或每 5s 吐一字节（低于读超时）就能拖死 IO 线程并 OOM（手表堆仅数百 MB）。现在按 64K 字符封顶，
  超限截断并打 `…[truncated]`。
- **取消不断连接**（高）：`cancelCurrentExecution()` 以前只置标志，流式读阻塞在 socket 上不会醒 ——
  点取消后请求仍跑满读超时（默认 40s、可设 180s）。现在持有 `activeConnection` 并在取消时 `disconnect()`；
  顺带把"我们主动断开导致的 IOException"按正常收尾处理（否则用户点取消会看到"网络通信异常"）。
- **MCP 工具不过审批**（高）：`requiresApprovalAlways` 现在把 `mcp_` 前缀的远端工具也纳入 ——
  远端 server 暴露什么能力本地不可知（可能是 shell / 文件系统），而 `assessTool` 对这类名字一律判"安全只读"，
  STANDARD/EXPERT 下会 AUTO_ALLOW，等于把远端能力接到无人值守通道。
  回归：`AgentToolRegistryMcpTest.remoteToolsRequireApprovalLikeAnyPrivilegedTool`（MCP 必批 + 元数据工具不必批 + run_shell 一如既往）。
- **未覆盖**：前两条没有单测（要真起 socket / 真取消流式请求），本轮只有编译与全量单测兜底。

**0.0.0.101 · 供应商档案满额/同名现在真的会拒绝（补 0.0.0.95 没修到的地方）**
- 红队在 0.0.0.100 用一条 POST 证伪了 0.0.0.95 那条修复：`ProviderProfileBook.add()` 在满 5 套或 id 重复时
  **原样返回**，而 `saveWebProviderProfiles` 把它当成功 —— 加第 6 套回 200 + `ok:true`，账本里只有 5 套。
  **上次只改返回码，没改"满额时根本不报错"的上游。**
- 修法：抽出纯函数 `rebuildProviderBookFromWebRows`，每加一行都检查"账本真的变长了"，否则整体返回 null；
  同一份提交里出现同名行也直接拒（名字就是界面上主键）。`ConsoleBridge` 据此回 `REJECTED`，
  而 0.0.0.95 已经把 `rejected` 与 `ignored` 分开、网页会报「保存失败」并保留输入 —— 这条链现在才真正闭合。
- 回归：`ConsoleProviderProfilesTest` 4 条（6 套必拒 / 同名必拒 / 正常载荷仍落库且沿用原 id / 空名与非对象行必拒）。

**0.0.0.100 · 整十发布点（第五次全代码审查 + 审批浮层吃掉手势）**
- **修（高，用户可感知）**：`ApprovalFloatingLayer` 为了"预合成"常驻组合、靠 `graphicsLayer(alpha)` 显隐，
  而 alpha=0 **不影响手势消费** —— 屏幕中部约 190dp 宽的带子把手势全吃掉，正文列表在那一段**竖划完全没反应**。
  修法：滚动容器 `verticalScroll(contentScroll, enabled = visible)`；隐藏时整棵语义树 `clearAndSetSemantics {}`
  （读屏也读不到隐藏的审批文案）。
- 5 路审查（聊天页 UI / 网络与 MCP / 特权层 / 红队对抗 / 文档与守卫）：报告与处置表见
  `docs/REVIEW-0.0.0.100.md`。其中**未修**的高危：MCP `readBody` 无字节上限（OOM）、
  取消不 abort 在途连接（点取消仍跑满读超时）、审批滑轨与主键**没有无障碍语义**（读屏无法完成审批）。

**0.0.0.99 · 控制台三处收口（令牌脱敏 / 500 留痕 / 开关不被弹回）**
- **令牌明文外泄**：`/api/state` 的 `tokenMasked` 用的是 `ConsoleToken.mask()`，而 mask 对 ≤4 位**原样返回**
  （那是给手表本机 UI 看自己访问码用的）—— 于是字段名承诺脱敏、实际把可用访问码写进每个响应体。
  新增 `ConsoleToken.redacted()`（固定 `••••`），对外一律用它；本机 UI 仍用 `mask()`。
  回归：`ConsoleApiTest` 断言 4 位令牌下 `tokenMasked == ••••` 且不含任何令牌片段。
- **500 零日志**：`serve()` 的兜底 catch 以前直接吞掉，真缺陷在真机上没有任何证据。
  现在 `Log.w(TAG, "serve 失败：<method> <uri>", failure)`。
- **开关被响应弹回**：文本/密钥/滑杆/下拉都有"脏键优先于快照"的保护，唯独开关没有 ——
  拨完到落盘之间（300ms 防抖 + 一次往返），任何一次 flush 的响应都会把刚拨的开关弹回旧值。
  现在 switch 的 `sync` 先查 `dirty` 里有没有它的服务端键。

**0.0.0.98 · 请求侧不再送孤儿 tool 回执（整段对话卡 400 的根因）**
- 上游要求每条 `tool` 消息都能找到发起它的 `assistant(tool_calls)`，只要有一条找不到就整单 400，
  而日志里只有一句不相关的错误 —— 表现是**整段对话长期卡在"网络通信异常"**。
- 孤儿有两个来源：上一次请求被取消（回执写一半）、按条数裁剪正好切在"发起 → 返回"中间。
  旧实现一处只补不删（`sanitizeConversationHistory`）、另一处完全不处理（请求侧裸 `takeLast(turns*2)`）。
- 修法：抽出 `ConversationWindow`（纯逻辑，4 条单测）：`sanitizeForRequest` 补缺失回执 + **丢孤儿**；
  `trimRecentTurns` 取最近 N 条并保证不以 TOOL 开头（丢掉开头连续的 TOOL 是安全的：发起方若还在必定排在前面）。
- 顺手踩到一个坑：补齐回执的内容原用 `JSONObject().apply{...}.toString()`，纯 JVM 单测里 `org.json`
  是桩（`isReturnDefaultValues = true`）→ `toString()` 为 null → NPE。改成字符串常量，
  顺带让这条路径不依赖 Android 运行时。

**0.0.0.97 · 安全护栏不再误杀普通文本；上下文轮数加夹取**
- **误杀（用户可感知）**：`SecurityGuardrail.assessTool` 对**整个 argsJson** 做致命命令子串匹配，
  而黑名单里含 `format ` / `wipe ` 这种短词 —— 搜「how to format a disk」、
  记「wipe cache 的步骤」都会被判致命指令硬拦，用户只看到"致命指令已被安全护栏拦截"，
  检索与记忆什么也没做。现在只扫 `command` 字段（run_shell 与自写工具的命令都在这个键），
  真正命令的拦截力不变（`run_shell` 的 `rm -rf /`、自写工具的 `mkfs.ext4` 都仍被硬拦，已各有用例）。
- **`maxContextTurns` 夹取**：控制台字段表下限写的是 0，属性本身不夹 ——存 0 之后 `takeLast(0)`
  **静默丢掉全部历史**，负数/超大值抛 `IllegalArgumentException` 被上层吞成"网络异常"。
  现在 getter/setter 都夹到 `MIN_CONTEXT_TURNS(1)..MAX_CONTEXT_TURNS(200)`，控制台字段表改成同源常量。

**0.0.0.96 · 两处切片守卫补锚点自证 + MCP 超时断言与假服务器解耦**
- `SettingsRootSnapshotTest`：`readBack` 切片原本没有锚点校验 —— 函数一改名 `substringBefore` 就返回整串，
  `missing` 必然为空，守卫永远绿。现在先断言锚点存在、切片长度 < 全文一半、切片里能看到
  `return SettingsRootSnapshot(`。
- `LongTermMemoryWriteTest`：`executeRememberFact` 的切片同理，补两个锚点 + 长度上界。
- `McpToolBindingTest.readTimeoutIsBoundedInsideTheBinding`：原来是"假服务器睡 900ms + 断言 < 900ms"，
  阈值与睡眠同值 —— 有人把睡眠调小，超时没生效也能过。现在睡眠 1200ms、断言 < 700ms
  （读超时 250ms + 450ms 余量），两头都留出了余量。

**0.0.0.95 · 「存储拒绝」与「后端没这个字段」分成两条通道**
- 症状（0.0.0.90 审查）：供应商档案写到第 6 套（上限 5）时，服务端把它塞进 `ignored`，
  网页据此当成"后端还没这字段"的草稿 → `pruneDrafts()` 立刻删掉 → **用户改动静默回滚，界面还提示"已保存"**。
- 修法：`ConsoleWriteResult` 加 `REJECTED`；服务端分 `ignored`（未知/只读）与 `rejected`（存储拒绝）两个数组；
  网页对 `rejected` 报「保存失败：手表拒绝了 N 项」并**保留输入**，不再当草稿处理。
- 回归：`ConsoleApiTest.storageRejectionIsReportedSeparatelyFromIgnored`（一个键 REJECTED、一个键 READ_ONLY、
  一个键 OK，断言三个数组各归各位）。变异验证：把 REJECTED 塞回 ignored，用例立刻红。
- **未做**：这条策略目前只有供应商档案一条真实触发路径；其它键都是"写即成功"。

**0.0.0.94 · 外观单例的用例隔离 + 控制台 stop() 不再打断在跑的请求**
- **测试隔离**：`WearAppearance` 是 Kotlin `object`，Robolectric 同一个 sandbox 里跨类复用 ——
  一个用例把风格切到 `M3_LIST`，下一个用例渲染出来的就是官方件版本，断言却以"找不到节点"的样子红。
  新增 `SettingsAppearanceResetRule`（before/after 都复位 风格/字号/强调色），已接到 4 个会渲染设置页的类上；
  规则自身的行为用 `ExternalResource.apply()` 包一层语句验证，**不依赖用例执行顺序**（2 条）。
- **控制台 `stop()` 顺序**：旧实现先 `shutdownNow()` 再关监听 —— 已开始的 handler 被直接打断，
  `clear-memory` 或一次 40 键批量写会停在一半。现在先关监听 → `shutdown()` + 200ms 有界等待 → 才 `shutdownNow()`。
  回归 `stopDoesNotInterruptAHandlerThatIsAlreadyWriting`：变异验证过（换回旧顺序立刻红）。
  注意这条只保证 **handler 跑完并落盘**；响应能否送到客户端取决于 NanoHTTPd 关连接的时机，不承诺。

**0.0.0.93 · 网页按钮与服务端 action 的契约**
- 审查发现：供应商档案那张卡的「测试连接」按钮打 `connection-test`，而服务端 `ACTION_NAMES` 里没有这个名字
  → **恒 404**，点一次红一次。两边各自自洽，任何单测都不会红。
- 修法：服务端补 `connection-test`（拿当前 Base URL + Key 打一次 `/models`，只报结论不改缓存）。
- 守卫：`ConsoleActionContractTest`（3 条）扫 `app.js` 里的 `actionName: '...'`，与 `ACTION_NAMES` **双向对齐** ——
  网页调了服务端没有的、或服务端登记了网页不用的，都会红。变异验证：摘掉 `connection-test` 后 2 条立刻红。
- E2E 新增 J 组 3 条：真点一次「测试连接」，断言不再是 404、且给出「连接成功/连接失败」明确结论（69 → 72）。
- 顺带修 429 的措辞：网页原来把「输错令牌被临时锁」渲染成「无法连接控制台服务」（还让用户去查网络）。
  现在 `api()` 单独抛 `throttled`，横幅写「尝试次数过多 · 连续输错令牌会临时锁定 60 秒」。

**0.0.0.92 · 补上子代理路径的沙箱闸门**
- 审查（0.0.0.90）发现：`executeSubAgentTool` **没有** `SandboxGate`，而主循环有 ——
  沙箱等级 `READ_ONLY` 时，主循环会挡下 RISKY/DESTRUCTIVE 命令，**子代理照样执行**，等级形同不存在。
- 修法：把主循环那段判定原样搬进子代理路径，且必须排在审批闸门**之前**（等级不允许就不该弹审批页）。
- 回归：`SandboxWiringGuardTest`（2 条源码守卫，带锚点自证与长度上界）——
  分别钉"两条路径都调用 `SandboxGate.blockMessage`"和"沙箱判定在审批之前"。
  **变异验证**：把子代理那段改成 `null`，守卫立刻红。

**0.0.0.91 · 修两处"点了没反应"的 UI 缺陷 + 三条假绿守卫**
- **官方两档子页弹窗全不出来**（高）：`SettingsSubPage` 在 `rowShell == PLAIN` 时早退到 `OfficialListSubPage`，
  而 `overlay` / `overlayBack` 挂在早退之后 —— M3_LIST / M3_TRANSFORM 下改 Base URL、API Key、
  语音密钥、终端输入、提示词、网络体检**点「编辑」毫无反应**，内层页返回还会直接跳回设置根页。
  修法：把 `overlay` / `overlayBack` 传进 `OfficialListSubPage`（浮层压在时钟之上 + 注册 BackHandler）。
  回归：`SettingsModelConfigRobolectricTest.officialListStyleStillOpensTheTextDialog`（删掉修复会红）。
- **触觉强度 / 播报队列点了圆点不动**（高）：`selected` 直接读 `preferences.*`，写存储不触发重组。
  修法：两处都改成 `remember { mutableStateOf(...) }`，回调里先更状态再落盘。
  回归：`threeHapticLevelsEachWriteThePreference` 追加"该行必须变成已选中"断言（删掉修复会红）。
- 顺带把单选行从 `clickable(role = Button)` 换成 `selectable(role = RadioButton)`：
  读屏能念出"单选按钮 / 已选中"，测试也终于能断言选中态。
- **三条假绿守卫修好**（0.0.0.90 审查点名）：`SettingsSubtitleLineGuardTest` 的锚点 `可进入行` 在源文件里不存在
  （切片实为 526 行整段）→ 换成真实锚点 + 切片长度/越界自证；`SettingsStylePolicyTest` 的
  `spec.shell != null` / `back in values()` 被类型系统保证恒真 → 换成逐风格钉死返回控件位置与控件族；
  `SettingsVisualGuardTest` 断言 `slot.contains("trailing")` 而切片起点正是声明该形参的函数 →
  改成钉"有 null 判定 + 真的被调用"。**变异验证**：把旧锚点改回去，7 条用例全红（改之前全绿）。

**0.0.0.90 · 第五次整十审查，修掉三条安全缺陷**
- 按"每 10 个内部版派 ≥5 个子智能体做全代码审查"跑了 5 路（设置页 / 控制台 / agent 核心 / 测试有效性 / 文档一致性），
  报告与处置表落在 `docs/REVIEW-0.0.0.90.md`（1 路失败，已补进下一轮计划）。
- **修①（高）**：`ShellPolicy` 的 `normalize` 把 `\n` 折成空格，`ls\nreboot -p` 归一化后只剩首词 → 判 SAFE，
  而 `sh -c` 会把两条都跑掉；现在按原始串的命令分隔符拆开逐条判、取最坏档。
- **修②（高）**：`rm` 只检查第一个目标，`rm -rf /sdcard/Download /data` 里的 `/data` 从未被查 → 只判 RISKY（可被记住）。
  现在每个非选项词都查，选项与目标任意排序也成立。
- **修③（高）**：控制台把 NanoHTTPD 的 `postData`（其实是**正文文本**）当文件路径读取并 `delete()`，
  且发生在鉴权之前 → 无令牌 POST 一个真实路径就能删任意文件。整段删除，正文按文本处理。
- **修④（高）**：审批回调缺失时默认放行（`?: true`），而 ViewModel `onCleared` 会把它置空 →
  回收瞬间排队的审批点自动通过。改成默认拒绝。
- 文档同步：HANDOFF §0/§0.5 全表重写（旧版 5 条已完成）、CONTEXT 两处写死的旧基线、
  M3_TRANSFORM"行转场 ✅"改成"未接线"、边缘缩放"0.70/0.50"改成"只淡出不缩放"、发布自检 7 项 → 8 条。

**0.0.0.89 · 网络/采样参数/模型端点三页进 JVM 回归**
- `SettingsNetworkAndHyperRobolectricTest`（6 条）：超时 55.4→55、重试 2.4→2、退避 3300→3400ms；
  top_p 0.63→0.65、最大 token 走台阶（拨第 3 级 → `TokenLadder[3]`）、空转止损 5.6→6。
- `SettingsModelConfigRobolectricTest`（4 条）：Base URL 弹层确认落盘 / **取消一个字不写**；
  API Key 弹层确认落盘；已有密钥时**屏上不出现原始密钥**（只出现 `maskSecret` 掩码）。
- 顺手把三处重复的 `setSlider` 收进 `SettingsUi`（测试辅助，不是生产代码）。
- **查到但没动的一件**：Wear M3 1.7.1 的 `Card` **只有带 onClick 的版本**（`javap` 实测签名），
  于是每张卡组都是一个"点了没反应"的 `android.widget.Button` 无障碍节点（真机 dump 可见）。
  两条路各有代价，写进 `docs/DECISIONS-PENDING.md` D5 等用户拍板，不擅动。

**0.0.0.88 · 设置页功能回归进 JVM + 修掉一个无障碍真缺陷**
- 新 4 套 Robolectric（真渲染 composable、点语义节点、读 `AgentPreferences` 真值）：
  外观深水区（触觉 3 档 / 字号 3 档 / 强调色 5 档 / 三条滑杆）、手势与侧键（四段各点一个动作）、
  供应商档案（切档案换模型、复制与删除）、导入导出（导出→改→导入 复原、垃圾输入一个字不写）。
- **查出真缺陷**：`SettingsThinSlider` 自绘轨道没有任何无障碍语义；补语义时又发现卡组外层
  `Card(onClick = {})` 会 `mergeDescendants`，把**两行滑杆并成一个节点**（实测区间取的是邻居的，
  第二个滑杆的 `SetProgress` 直接丢失 = 读屏拨不动）。修法：滑杆行自设空语义边界 + 轨道补
  `contentDescription` / `ProgressBarRangeInfo` / `SetProgress`；三个滑杆测试都断言"区间必须是它自己的"。
- `release-check.mjs` 增加第 4 项：控制台页面级 E2E 自动跑（令牌用 `su -c cat console_prefs.xml` 读，不用设环境变量）。
  实测 `--skip-build --skip-device` 直接 **69/69**。

**0.0.0.48 · 4 页标题与行名统一 + 会话看门狗（真机已验证）**
- 4 页子页标题改成与根页行名一致（模型与服务 / 模型参数 / 语音与唤醒 / 底栏副键），中英成对改。
- 新增守卫 `SettingsPageTitleMatchesRowTest`（中英各一条），**实测会红**：
  把 hyper_params 改回「推理参数」→ `chinesePageTitlesEqualTheirRootRows FAILED`，恢复后绿。
- 巡检判据收紧成「标题必须等于行名」，并加 `waitForTitle` 轮询 —— 点完立刻 dump 会读到
  动画中间帧（「语音与唤醒」被读成「启用语音识别」），那是取样太早，不是页面坏。
- 新增 `docs/tools/session-watchdog.ps1`：看宿主进程 / 会话文件增长 / GUI 探活。
  **GUI 未鉴权返回 401 = 服务在听，算活着**（`curl` 实测）。
**0.0.0.47 · 设置页 15 页全量巡检（真机已验证，报告 `docs/SETTINGS-SWEEP.md`）**
- `docs/tools/sweep-pages.mjs`：每页判据 = **能打开 + 能返回根页**，结果落
  `build-logs/sweep-0.0.0.47.jsonl`。**15 / 15 打开，15 / 15 返回。**
- **查出真问题**：4 页子页标题 ≠ 根页行名（模型与服务→模型与端点、模型参数→推理参数、
  语音与唤醒→语音输入、底栏副键→手势与侧键），破坏 `docs/SETTINGS-IA.md` §4 的
  「页面标题 = 根页行标题」。修法是字符串成对改 + 同步 `SettingsIaDocNamingGuardTest`。
- 自动化的四个坑（步长 1 格≈1/8 行、找不到≠在下面、别等坐标稳定、返回后要先回顶）
  都写进脚本注释与 CHANGELOG，别再踩第二遍。
- **未收口**：第 2 页「模型参数」在整套自动化里偶发点空（手动 probe 正常，标题 `推理参数`）——
  脚本落点问题，不是页面问题；下轮改成"点完验证，没打开同坐标重试一次"。

**0.0.0.46 · 设置页去「假 M3E」第 2 步（真机已验证）**
- **整页手搓超椭圆 → 官方 `Card` 分组卡**。旧实现 `SettingsBalloonGroup` 用 `SettingsCurveGeometry`
  自己算屏幕弦长、把整页（连分区标题）裹进一张闭合超椭圆里；圆角、色调、涟漪全是自绘 ——
  这是"像 M3E 但就是不对"最大的一块。
- 分组规则改在 `SettingsPageChunking`：**连续的 CARD_ROW 拼一张卡，分区标题与卡外行动各自断开**。
  原来"一页只用一张主气球"的规则连同它的守卫断言一起改掉（`SettingsPageChunkingTest` 现在钉新规则）。
- 卡片宽度 = `SettingsContentWidth` 176dp = **实测 352px**，与卡片档 hero 卡同一把尺子、符合硬约束。
- 组内行不再各自按弦长缩放（那会让卡内文字左右不齐）：缩放责任下沉给卡（`CardEdgeZoom`，本项目
  `MinScale = 1.00f`，即只淡出不缩放）。`SettingsDotRuleTest` 的断言按新契约改写。
- 根页四个分区拆成 四张卡 + 四个小标题，外层补了水平居中（否则小标题被卡片圆角压住）。
- 证据：`docs/device/v11/cardgroup-root-top.png`、`cardgroup-root-scrolled.png`、`cardgroup-subpage.png`。

**0.0.0.49 · 全代码审查（第一次按新规派 5 个子智能体）+ 修 P0 与导航缺陷**
- 报告：`docs/ARCH-AUDIT-0.0.0.49.md`。基线：153 文件 / ~30876 行 / 17 包；
  测试 1295 条 / 189 套件；`presentation.ui.settings` 占 29%（9038 行）；8 个上帝文件占全项目 30%。
- **P0 已修**：`isMinifyEnabled = true` 但从未接 `proguardFiles` —— 1377 字节的 keep 规则从没生效。
- **驳回一条**：两处 `ui-tooling` 是 wear 与 androidx 两件不同的包，不是重复。
- **实测撤回一条**：`maxParallelForks=4` 50.3s vs 1 fork 51.3s（差 2%，噪声内）；瓶颈是编译。按简洁优先不加。
- **导航缺陷已修并真机验证**：`网络体检` 返回键直接跳根页 → 现在回父页。新增 `overlayBack` 钩子 + 守卫测试。
- 审查列出的重复控件 13 组、性能热点 13 处、死代码 52 个“仅单测引用”声明，全部落进报告，按优先级排好。

**0.0.0.51 · 拆上帝文件第一步 + 行组件去重（真机冒烟通过）**
- 触觉三件套搬到 `SettingsHaptics.kt`（56 行）；`SettingsShared.kt` 2236 → 2203 行。
- `SettingsSplitToggleRow` / `SettingsSubRadioRow` 从"复制函数体"改成"一次委托"，各去掉一段重复实现。
- 纠正假注释：SplitToggleRow 注释说走官方 `TextToggleButton`，实际是行尾手搓开关（官方那个整宽会吞右槽）。
- `HapticAmplitudeTest` 改读新文件，并加一条"触觉不许散落回 SettingsShared"。
**0.0.0.52 · 拆上帝文件第二步：滑杆搬家**
- `SettingsSliderRow` + `SettingsThinSlider` + 滑轨常量 → `SettingsSliderRow.kt`（194 行）。
  `SettingsShared.kt` 2203 → **2043 行**。
- 三个辅助放宽为 `internal`；`SettingsVisualGuardTest` 的强调色守卫改成"允许两个文件、总数仍 6"。
- 真机冒烟：网络与请求页滑杆渲染正常（`docs/device/v11/slider-smoke.png`）。
**0.0.0.53 · 拆上帝文件第三步：开关族搬家**
- `SettingsSwitchRow` / `SettingsCompactSwitch` / `SettingsSplitToggleRow` → `SettingsSwitchRow.kt`（115 行）。
  `SettingsShared.kt` 2043 → **1959 行**（三轮累计 −277）。
- `SettingsSlotRow` 放宽为 `internal`；删掉三个只在注释里出现的 import。
- 真机：工具与 MCP 页开关正常（`docs/device/v11/switch-smoke.png`）。
- **新发现的密度问题（待用户拍板）**：行内 148dp − 开关 44dp − 间隙 10dp = 左槽 94dp ≈ 188px，
  7 个汉字（≈105dp）必折行。三个选项：①开关缩到 40dp ②标签字号降到 14sp ③允许两行但把说明行让出来。
**0.0.0.54 · 拆上帝文件第四步 + 清冗余图标**
- `SettingsNavRow` + 四个排版令牌 + `SettingsStatusBlock` → `SettingsRowText.kt`（122 行）。
  `SettingsShared.kt` 1959 → **1866 行**（四轮累计 −370）。
- 删 10 个不会被选中的启动图标 webp（33 KB），APK 4.13 → 4.10 MB。
- 强调色守卫从"钉文件名"改成"钉规则"（页面文件 0 处 + 全站总 6 处），拆文件不再误报。
- 真机冒烟：根页/子页/时钟/卡片正常。
**0.0.0.55 · 拆上帝文件第五步 + 修两条假绿守卫**
- 单选族 → `SettingsRadioRow.kt`（133 行）；`SettingsShared.kt` 1866 → **1754 行**（五轮累计 −482）。
- `SettingsSubtitleLineGuardTest` 锚点去掉 `private `：它俩已改 `internal`，
  而 `substringAfter` 找不到会返回整文件 → 断言恒真（假绿）。现在重新有牙。
- 性能实测（gfxinfo，根页来回滚 8 趟）：1399 帧 / 11 卡顿 0.79% / p90 18ms / p99 20ms / slow bitmap 0。
  **结论：不做"拆巨型 lazy item"那刀** —— 没有数据支撑。
- 真机冒烟正常。
**0.0.0.56 · UI 第一优先：四套风格的槽位表**
- 用户判定风格"大杂烩"，要求每套独立自洽。**实测只有 4 套**（气泡/方角/大卡片/终端），
  文档写"5 种"是错数；病根是 `WearAppearance.style ==` 散在 10 处。
- 新增 `SettingsStylePolicy`（8 槽位声明）+ `SettingsStylePolicyTest`（5 条守卫）；
  已接线 2 处（子页 backInList、终端等宽）。
- 计划/验收口径：`docs/UI-STYLE-PLAN.md`。

**0.0.0.58 · 风格扩到 6 套（可选中，两套待接线）**
- 新增 `M3_LIST` / `M3_TRANSFORM` 枚举 + 中英字符串 + 槽位表两行；真机外观页已列 6 项
  （`docs/device/v11/styles-6-list.png`）。
- **未接线**：`SettingsStyleM3List.kt` 0 调用点，选 5/6 仍走旧渲染；守卫里
  `notYetWired` 显式放行，只许变短。
- 测试同步到 6 套：1305 条 / 191 套件 / 0 红 / 1 skipped。
**0.0.0.87 · 控制台页面级 E2E（真浏览器）+ 两个真缺陷（代码与单测已验证，装机待 USB 恢复）**
- 新工具 `docs/tools/console-e2e.mjs`：headless Edge + CDP 驱动真页面，**断 DOM 和抓到的请求**。
  做法先在 `Page.addScriptToEvaluateOnNewDocument` 里包一层 `window.fetch`，之后"有没有发请求""发了什么"都是抓到的证据。
  覆盖 A–I 九组：认证闸门 / 令牌弹层 / 十个页面 / 搜索跳转 / 非法 JSON 拦截 / 文本域写回 / 滑杆写回 / 三档皮肤 / 零 JS 异常。
- **查出的缺陷 1（严重，会毁数据）**：`Content-Type: application/json` 不带 charset 时，NanoHTTPD 按 US-ASCII 解 body，
  网页里输入的中文被逐字节换成 U+FFFD **再落库，不可逆**（写「中文探针-ABC」，读回来 12 个 `�`）。
  修法：`ConsoleCharset.withUtf8()` + `ConsoleServer.forceUtf8Charset()` 在 `parseBody` 前补 charset=utf-8 并即时还原请求头；
  网页端同时显式声明 `charset=utf-8`。守卫 `ConsoleCharsetTest` 5 条 + E2E 的 F3（中文原样往返）。
- **查出的缺陷 2（小）**：`/api/state` 的 `capabilities` 没有设备名字段，网页顶栏永远是「当前设备」。
  现在 `ConsoleBridge` 把 `Build.MODEL` 带进能力表，顶栏实测显示 `TicWatch Pro 5`。
- 顺带纠正上一轮的判断错误：`customHeaders` / `requestHeaders` **不是服务端键**，网页把它们存本地草稿并发「只保存在本地」横幅；
  我原来写的"非法 JSON 没写回"是恒真断言（两边都取 `{}`），现在改成"记录到的 POST 数为 0"。
- **已补真机验证（23:20）**：装 `0.0.0.87` 后，不带 charset 写「中文探针-ABC」能原样读回、`deviceName = TicWatch Pro 5`、
  控制台 E2E **69/69**。同轮还揪出并修掉第三个缺陷：保存偶发 9 秒超时（详见 §0.0.5 与 `docs/ACCEPTANCE-MATRIX.md` §2.9）。
- **设备掉线期间的替代产物：JVM 上跑真 Compose**（Robolectric 4.18.1）。`SettingsPagesRobolectricTest` 直接渲染
  「网络与请求」「模型参数」「语音转写」三页真 composable，点语义节点、读 `AgentPreferences` 真值：
  仅 WiFi 请求 / 触觉反馈 / 开启 SSE 流式 / 极速 0.2 预设 / 语音转写开关 —— **5 个键的功能实测从"只有真机能验"变成 JVM 上 5 秒跑完**。
  另加 `SettingsSwitchRowRobolectricTest` 3 条（文案、点击取反、无障碍状态描述）与 `WearComposeSmokeTest` 1 条探针。
  单测基线随之 1314 → **1327 条 / 198 套件 / 0 失败**；覆盖 15 个设置键 + 六套风格 + 三档安全模式（明细见 `docs/SETTINGS-FUNCTIONAL-TEST.md` §〇）。

**下一步（下一轮直接从这里开始）· 先补真机，再继续 UI**
1. **插回手表 USB**（✔ 23:05 已恢复）→ 装 `0.0.0.87` → 跑 `node docs/tools/console-e2e.mjs`（✔ 69/69 通过）。
   下轮第一件事改成：把控制台 E2E 接进 `release-check.mjs` 当第 8 项，避免它再退化成"只有想起来才跑"。
2. 设置页功能实测剩下三页（模型参数 / 网络与请求 / 语音与唤醒）改用 instrumentation 节点点击，别数表冠格数。
3. 剩下 8 处 `style ==` 逐个改成读表（每处一跑单测 + 真机）。
4. 大卡片档（M3E 基准）全链路换成官方件：开关 → `SwitchButton`、滑杆 → `Slider`、
   单选 → `RadioButton`、返回 → 列表首项（已是）。**这一步会动像素，先出对比截图给用户看。**
5. 收口气泡/方角/终端三套，各写一节"风格说明书"进 `UI-STYLE-PLAN.md`（6 套已全部接线，见 §0.0.2 总表）。

1. 按审查报告 §5 动手砍：先删死分支（不可达的超椭圆外壳 + `cardPath` + `RootSectionRow`，约 290 行，零风险）。
2. 再合并行组件四份、卡壳三份、分隔线三份（约 185 行，可见一致性收益）。
3. 0.0.0.50 发布点：跑 `node docs/tools/release-check.mjs`，7/7 通过后打 tag。
1. 修 4 页标题与行名不一致（字符串成对改 + `SettingsIaDocNamingGuardTest` 同步），把巡检脚本的
   "点空重试"补上，让 15/15 稳定复现。
2. 去「假 M3E」第 3 步：`SettingsThinSlider` / `SettingsCompactSwitch` / 手绘 radio 换成官方
   `Slider(segmented)` / `SwitchButton` / `RadioButton` —— **注意**：上一任在代码注释里写了
   "为什么不用官方 Slider（52dp 分段胶囊铺满强调色太重）"，这是审美取舍，动手前把两版截图摆给用户看。
3. 第 4 步：分区标题那根手绘强调色短横（"沟里的短横"）与 `> ` 前缀，换成官方 `ListSubHeader` 语义。
4. 密度：外观页每个风格选项占 145px（标签 + 两行说明），一屏只放 1.5 个 —— 说明压到一行。

**已完成（别再重做）**
- 卡片粘连：根因是 `RootContentRow`/`SettingsStaggeredRow` 内层为 **Box**，兄弟 `Spacer` 会叠放不产生间距；改为卡片自身 `padding(bottom)`。
- 卡片宽度：**一律 352px / 176dp**，边缘缩放恒 1.0、只淡出（0.45）。
- 品牌图：10 家官方 SVG；点阵角色已删除；`BrandAssetsTest` 钉住"文件必须不存在"。
- 指示器：官方 `CircularProgressIndicator`，每卡一个（没数据也画轨道）。
- 返回控件：卡片档子页的返回是**列表首项**，跟着列表滚；下拉退出手势常驻。
- 信息架构：四意图分区 + 15 行（S1 4 / S2 3 / S3 4 / S4 4）；「网络与请求」页；网页体检改挂；
  **底栏副键与特权执行已从「关于」内层提升为一级**（关于现在是单页）。
- 真实设置：**20 / 20**，每项都有单一消费点 + 落盘守门；20 个滑杆全部带"这个数字改变什么"的说明行。
- Lux 终端：v1 快捷命令 → v2 自由输入 → v3 历史 + 清屏 → v4 快捷位；真机验证"保存 → 落盘"链路。
- 网页控制台：10 页 / 63 行；接口 200 / 无令牌 401 / POST 写入通过；三档皮肤真浏览器截图验证。
- 主气球品牌竖线、连续列表（相邻助手回复共享一个面）、官方 `MotionScheme.standard()` 都已落地。

**P0 / P1 / P2 / P3 —— 全部收口**
- P0：卡片重合 ✅ / 返回控件 ✅ / 字体"过扁" ✅（审计完成：主题行高 1.25–1.33 比 Material 1.43 紧，
  但直接抬到 1.42 会打破 `ApprovalBandMetricsTest` 的几何推导，**改的正确顺序写在 `docs/DESIGN-SPEC.md`**）。
- P1：触觉语义 ✅（官方 primitive + 三档强度）、圆环规则 ✅（每卡一个）、
  **验收矩阵 ✅**（表冠 × 三条滚动实现、触摸拖拽/fling/下拉退出，见 `docs/ACCEPTANCE-MATRIX.md` §2.5–2.7）。
- P2：`MotionScheme` ✅、品牌视觉重心 ✅、连续列表 ✅。
- P3：控制台 ✅（验收 + 键表守卫）、设置风格 **6 套** ✅、20 设置 ✅、Lux 终端 ✅。

**结构性守卫（16 条，改代码前先看这里）**
过冲 / 死文案 / 说明行 / 文档命名 / 网页键表漂移 / 品牌资产 / 设置覆盖 / 结构守卫 / 落盘守门 / 验收矩阵 …

**上下文插件（fact_register）—— 用户 2026-11-15 装的"自己管上下文"能力**

实测结论（第 53 轮）：
- **能用的**：`fact_register({fact, tag})` 钉住一条 ≤160 字的事实，它会随每一步的工作上下文重新投影；
  `fact_register({revoke: tag})` 按标签整组撤销。两者都实测通过（pin 4 条真事实 + 9 条容量测试，按 tag 撤销两组）。
- **上限 12 条**，超出丢最旧的（文档行为；我无法直接观测到自己那行，只能信文档 + 用 tag 管理）。
- **没有的**：本会话没有分页工具命名空间（`tool_activate` 返回 `paged namespaces: (none)`），
  也没有"手动触发压缩 / 查看上下文占用"的工具 —— 压缩是 harness 自动的，我触发不了。
- **压缩确实存在**：本轮会话开头的 checkpoint 消息就是证据（更早的一段被压缩成了摘要）。

**我现在的用法（每轮开工顺手做）**：
1. 先读本文件（唯一记忆源），2. 核对 `version` / `baseline` 两条事实是否还准，不准就重新 pin，
3. 每轮结束前把"下一轮第一件事"写进下面这一节（比 pin 更耐久，因为它在磁盘上）。
**两条会反复咬人的规则**
1. **设置页 DSL**：行在**收集期**注册（`SettingsSubPage` 调一次 `registry.rows()`），
   **不能用 `if (状态) { row {} }` 增删行**；总是注册行，把状态读取放进行内容的 lambda，或用 `enabled =`。
2. **文档名必须等于界面名**：`SettingsIaDocNamingGuardTest` 钉住 19 个页面/分区的界面真实文案；
   写文档时**先 grep 界面文案再落笔**。

**环境坑（每次都会踩）**
- **Robolectric 已在用（0.0.0.87 起）**：设置页的"点了有没有反应"可以在 JVM 上断，不必等手表。
  配方：`testOptions.unitTests.isIncludeAndroidResources = true`；测试类上 `@RunWith(RobolectricTestRunner::class)`
  `@Config(sdk = [35], qualifiers = "zh-rCN")`（不写 qualifiers 断言中文会全红，默认是 en-US）。
  `android-all-instrumented` 的 197MB jar **不在仓库里**，放在 `D:\gradle-home\robolectric-deps\`
  （`build.gradle.kts` 里 `robolectric.offline=true` 指过去）；换机器/清缓存后要重新放，否则报 `Path is not a file`。
  两个坑：①`performScrollToNode` 会撞上两个可滚动节点 → 用 `hasScrollAction() and keyIsDefined(CollectionInfo)`
  取列表那个；②同一句文案可能既是分区标题又是行标签（「语音转写开关」）→ `filterToOne(hasClickAction())`。
- 无 shell 工具：一切经 `run_code` + `node:child_process`；gradle 必须给全 env。
- 表冠注入走 `su`，每次都弹 Magisk toast：**把连续滚动合并成一次 `su` 调用，等 6 秒再截图**。
- `git push` 常断：`-c http.curloptResolve=github.com:443:<ip>`，轮换 140.82.112/113/114/116.4。
- 批量改代码的四个坑：`git add -A` 会扫进子代理半成品；常量插到行尾会合并成一行；抽多行块时别假设单行；
  **`if` 在收集期求值**（见上）。
- 自动化导航"卡住"的真相（第 52 轮查明）：**点击落到了「输入命令…」这类行上，弹出对话框盖住整页**，
  dump 里全是弹层节点，看起来像"页面滚不动"。**不是焦点丢失**（我上一轮写错了，已改正）。
  解药：每次点击后检查是否出现 `取消/完成`，出现就 `keyevent 4` 关掉；工具在 `docs/tools/nav.mjs`（`tapRow` 自带这个自检）。
- 网页控制台截图：`.mjs` 不能用 `require`；headless Edge 用 `start /B` 拉起会被杀掉，
  **必须"启动浏览器 + 截图"在同一个进程里**（`docs/tools/console-shot.mjs` 已封装）。

**发布自检（一条命令）**

    node docs/tools/release-check.mjs

会跑 4 段共 **9 条判据**：clean 构建 + 全量单测 + APK 产出 + 设备在线 + 真机安装 + 进入设置页 + 四分区按序 +
卡片几何采样 + 控制台页面 E2E，全过才 exit 0。
可 `--skip-build` / `--skip-device` / `--skip-console` 分段跑。

**下一步（下一轮直接从这里开始）· 2026-11-17 更新**

1. **设置页全量巡检**：`build-logs/sweep2.mjs` + `docs/tools/nav.mjs`，每批 5 页分次跑，判据"能打开 + 能返回根页"（上次跑超时中断）。
2. **0.0.0.50 发布点**：还差 6 个内部版；到点跑 `node docs/tools/release-check.mjs`，7/7 后打 tag。
3. 可选：行高 1.42 的版式手术（**必须先问用户**，顺序见 `docs/DESIGN-SPEC.md`）、控制台页面内容扩充。

完整欠账清单（9 条，含验证方式）在 `docs/HANDOFF.md` §0.5。

**0.0.0.291 追加 · 设置页重建：M3E + 终端，两套外壳一份数据**
- 事实：`SettingsStyle` 10 值 → `M3E` / `TERMINAL`；九个历史名字在 `fromStorage` 里全部落到 M3E（`SettingsStyleMigrationTest` 8 条钉住）。
  数据层新文件 `ui/settings/SettingsSpec.kt`（25 项、纯函数）与 `SettingsStore.kt`（唯一写入口 + `SettingsChangeBus.bump()`）。
- **新增 44 条判据**：条目清单与顺序、密钥只有掩码、步进落在栅格上、端点校验、终端行数推导（192dp→8 行 / 233dp→11 行）、
  表冠像素→行累计、字符协议（`[ ON  ]` 与 `[ OFF ]` 等宽）、圆屏缩放的单调性与下限（`CircleFitTest` 7 条）。
- 真机（Pixel Watch 2，192dp）实测：
  - M3E 圆外可见像素 **678 → 29**，最大越界 **153px → 98px**，且剩余为暗化字形，无硬切（探针 `docs/tools/circle-fit-probe.py`）。
  - 终端 8 行整行落位，`terminal-current-384.png` 里的首尾半行裁切消失；底部状态行 `1/5 · 28L · 连接` 正常。
- **两条未解**（都记在 `CHANGELOG.md`）：
  1. `ScreenScaffold` 的 `timeText` 槽位在 1.7.1 不渲染 —— 槽位里放纯色 `Text` 同样不可见，M3E 页因此没有时钟。
  2. 终端顶栏版本号不上屏：代码里 `wristagent v` + `BuildConfig.VERSION_NAME`（dex 里已是 `wristagent v0.0.0.291` 字面量），
     设备上只显示前缀；拆成两段后仍如此，未定位。
- 下一步：①查上面两条；②233dp（TicWatch）上复测两套外观；③`release-check.mjs` 里依赖旧设置页的检查需要按新 UI 改写。

**0.0.0.293 追加 · 设置页容器变形（预览版，用户验收后决定留/弃）**
- 变成什么：第一层的分区卡与第二层的标题条是**同一个容器**。点卡片 → 卡片自己升到页顶、
  收窄成标题条、右侧"6 项"化掉；返回 → 落回原来的槽位。官方三层接线：
  `SharedTransitionLayout` → `AnimatedContent` → 两端各挂一次
  `Modifier.sharedBounds(rememberSharedContentState(key), animatedVisibilityScope, resizeMode = RemeasureToBounds)`。
  **1.10.4 里这些 API 已转正，一个 `@OptIn` 都不用加**（全量扫 `classes.jar` 只有注解类自身带
  `ExperimentalSharedTransitionApi` 字符串；官方 samples 也没有 `@OptIn`）。
- 真机踩到的两个坑（都在第一版）：
  1. `CircleFit` 用 `graphicsLayer` 缩放，lookahead 看到的仍是没缩过的布局宽 → 共享元素起点先跳再走。
     解法：参与变形的行改用 `settingsChordWidth`（比例仍是弦长÷屏宽，但改成**布局宽度**），
     `fillMaxWidth(比例)` 是从起点收的，必须再套一层 `Box(fillMaxWidth, contentAlignment = Center)`，
     否则整行左偏（实测 288 宽的卡贴在 x=20，右边缘只到 308）。
  2. `CardDefaults.Height`（64dp）不能照抄到标题条上：官方 `Card` 的 `defaultMinSize(64dp)` 落在
     `heightIn(48dp)` 之内是空操作，真机量到的行高就是 96px（48dp）。抄 64dp 会让标题条高 32px，
     落地时往上一弹。标题条因此用 `heightIn(min = SettingsLayout.RowMinHeight)`。
- 标题条是**自绘容器**（`Clip` + `background(containerColor)` + `CardDefaults.ContentPadding`），
  逐项对齐官方 `Card` 的颜色/形状/内边距。不复用 `Card` 的原因：这个版本里 Wear 的 `Card`
  只有可点击重载，一个点了没反应的卡片比没卡片更糟。
- 只接了第一层→第二层。第二层是导航行 + 开关行混排，只给导航行收窄会破坏"胶囊尺寸统一"，
  所以第二层→第三层仍是轻淡入淡出（150ms 淡入 / 90ms 淡出，延迟 60ms，不抢容器的戏）。
- 验证方式：`settings put global animator_duration_scale 10` 把弹簧放慢 10 倍，
  连拍抓到 6 帧轨迹（起点在拍击位置、终点与静止态逐像素一致、返回方向同样成立），
  随后把 scale 复原。冷启动到底层页两次截图 hash 一致。
- 判据：单测仍 **1119 条 0 红**（动效属 TDD 豁免项，未新增用例）；logcat 无异常。
- 未做：`SettingsHeaderCard` 未参与第二层→第三层的变形；`docs/tools/release-check.mjs` 仍待改写。

**0.0.0.294 追加 · 设置页手势返回（三条），标题条换成官方 `Card`**
- 用户要的三条（原话"点一下那个胶囊就可以回去，然后左滑还可以回去"，另加"设置页面最顶上猛向下滑就可以回去，
  因为进设置是从语音键上滑，相反的手势就能回去"）：
  1. **点标题胶囊返回**：`SettingsHeaderCard` 加 `onClick`，第二层与三个详情页的标题条都可点，动作与物理返回键同一个 `goBack`。
  2. **左滑返回**：任意层级，滑过 56dp 判定（20dp 短滑不动）。
  3. **第一层顶部猛下滑退出设置**：位移 ≥64dp **且** 抬手间隔 ≤400ms；慢拖只当普通回弹。
- 三条收敛到**一个指针节点**（`Modifier.settingsGestureBack`，挂在 `SettingsRouteHost` 外层的
  `SharedTransitionLayout` 上），靠"先到先锁 + 1.4 横纵比"互斥，不会一次滑动触发两条。
  挂在 content 里不行：`AnimatedContent` 转场期间 `content` 被调用两次，手势节点会重复注册。
- **为什么手写**：官方 `SwipeToDismissBox` 的锚点写死在 `Default→0f` / `Dismissed→+屏宽`，
  只支持"左边缘起手向右滑"，`swipeableState` 是 `internal`，改不了方向。
- **为什么不用 `NestedScrollConnection`**（这是踩过的坑）：`silkyRotary` 里的 `rotaryScrollable`
  会自建 `NestedScrollDispatcher` 往祖先派发，而且派发前已经 `reverseIfNeeded()` ——
  **转表冠会被读成"向下拖"**，两路 `source` 都是 `UserInput`，区分不了。指针流里没有表冠。
- 标题条**不再自绘**，改用官方 `Card` 的两个重载（带 `onClick` 的可点版 / 不带的静态版）。
  0.0.0.293 注释里"Wear 的 `Card` 只有可点击重载"是**错的**（`NonClickableCardKt` 一直在），已改正。
  行高仍是 96px（48dp），与导航行逐像素一致。
- 第一层的 `rememberTransformingLazyColumnState()` 提到 `M3ESettingsScreen`：手势要在**起手那一刻**
  读 `canScrollBackward`，而那个判断发生在页面之外。
- 真机矩阵（Pixel Watch 2 / 192dp，逐项截图核对）：
  点胶囊→回上一层 ✅ / 点滑杆 `+` 0.7→0.8 且不返回 ✅ / 短左滑 20dp 无反应 ✅ / 长左滑 65dp 返回 ✅ /
  顶部猛下拉 70dp·150ms 退出 ✅ / 顶部慢下拉 70dp·900ms 不退出且回弹（截图与之前逐字节相同）✅ /
  **非顶部猛下拉只滚回顶部、不退出** ✅。
- 已知取舍：文本详情页的 `BasicTextField` 单行光标拖动会优先被判成"返回"。
- 判据：单测 **1119 条 0 红**（手势属 TDD 豁免项）；logcat 无本应用异常。
- **仍未做**：第 10 项（4 个文本项加"建议在手机端输入"的提示）。前提是先决定要不要把网页控制台的
  访问码入口加回来 —— 控制台本体（`ConsoleServer` + `assets/console/*`）全在，但**手表上没有任何 UI
  读那 4 位访问码**，用户拿不到码，网页永远 401。详见 `docs/QUESTIONS-FOR-PREVIOUS-DEV.md` E1/E4。
- 第 13 项（官方列表三件套）**未动**，原因见上面 §0.5 的"待用户拍板"。

**终端风格 · 用户实测反馈（2026-12-06，**未修**，用户明确要求先记下来）**
用户切到终端风格后**完全无法使用**，原话："所有设置都改不了也没法用"、"切换之后就完全没法用了"。
两条具体现象（用户口述，未复现测量）：

1. **改不了任何设置项**：终端风格下没有可点击进入编辑的入口 —— 点行没有反应，进不了数值/选项/文本页。
   用户因此连"把风格切回 M3E"都做不到，只能靠 `pm clear` 恢复出厂（本轮已代为执行）。
2. **滚动卡在分区内**：一个分区块内的项目滑过去之后，要**非常快地表冠急转**才能翻进下一个分区；
   正常速度转不过去。怀疑与 `TerminalSettingsScreen` 的逐行光标（`nearestItemRow`）和
   非吸附的 `rotaryLinesToScroll` 有关，但**尚未验证**。

- 影响面：只要用户把 `settings_style` 切成 `TERMINAL` 就会锁死，属于**严重可用性缺陷**，
  优先级高于任何外观打磨。
- 修的时候顺带做两件事：①终端风格必须能用**触摸**完成全部编辑（不能只依赖表冠）；
  ②给一条"无论什么风格都能回到 M3E"的退路（例如风格选择器常驻可点，或长按返回键复位外观）。
- 现场：2026-12-06 13:14 已 `adb shell pm clear dev.ghr.wristagent` 恢复出厂，
  `settings_style` 回到默认 `M3E`（`SettingsStyle.Default = M3E`）；端点回到 `https://api.deepseek.com`、
  密钥清空、聊天记录清空。装的是 `0.0.0.293`（含容器变形）。

**M3E 设置页 · 用户反馈第三轮（2026-12-06，**待修**，用户原话"到时候一起修了，你全都记好"）**
用户对容器变形的评价是正面的（"太舒服了"、"真可以啊"），这一轮全是打磨项，按他的说法攒一批一起改。

1. **胶囊字号偏小**。行"滚到中间会展开"（弦长变宽）时，字应该跟着变大；现在不管多宽都是同一档
   （`SettingsNavRow` / `SettingsHeaderCard` 都是 `bodyLarge`）。用户原话："感觉这个小胶囊它的字体偏小"。
2. **滚到最顶没有"选中"的感觉**。列表首项贴着顶部平铺，永远到不了屏心，所以没有"当前项"的观感。
   用户要的是：**首项也能滚到中间**（"让它也被选中的感觉"）。做法是把 `SettingsScreenScaffold`
   的 contentPadding 顶部补到 `(屏高 − 行高) / 2`，让首个 item 能停到中线，再靠
   `RotaryScrollableDefaults.snapBehavior` 吸附过去。**注意别把 `flingBehavior` 换成
   `snapFlingBehavior`** —— 0.0.0.292 已证明它让初始停靠位置忽上忽下。
3. **变宽时文字要显示得更全**。原文"放大的时候可以让文字显示多一点、再全一点"。
   即行变宽时放宽 `maxLines`（现在 `maxLines = 1` 且两列各 `weight(1f)`，右侧取值会把标题挤掉）。
   代价：行高会随行数变化，需要确认共享元素的落地不跳（`sharedBounds` + `RemeasureToBounds` 能吃住）。
4. **标题条落地后文字要居中**。现在 `SettingsHeaderCard` 是 `contentAlignment = CenterStart` +
   `textAlign = Start`（刻意与第一层卡片的标题左对齐一致的），用户要它**飞到顶部后居中**。
   用户还追问了一句"能做到吗"——能，改对齐即可。

- 4 是单行改动，可以随时先做；1–3 会动行几何，建议一起做一遍再上表量测。
- 同轮用户还问"胶囊飞上去之后还有没有什么其他动画能加"，候选与取舍见下一段。

**M3E 设置页 · 可加的动效候选（2026-12-06 整理，**一个都还没做**）**
按"性价比 ÷ 穿帮风险"排，全部是官方 API，不新造接口。

| # | 动效 | 怎么做 | 成本 | 风险 |
|---|---|---|---|---|
| 1 | 按下反馈 | 自绘容器没有涟漪，给按下的行加 `graphicsLayer` scale 0.96 + 弹簧 | 极低 | 无 |
| 2 | 读数滚动 | 数值变化时用 `AnimatedContent` 竖直切换读数 | 低 | 无 |
| 3 | 表冠落位回弹 | 吸附后加一点 overshoot（`MotionScheme.standard().defaultSpatialSpec()`） | 低 | **别动 `flingBehavior`**，见 0.0.0.292 的踩坑 |
| 4 | 取值"长大"成大字 | 进数值页时把行右侧取值用 `sharedElement`（内容一致时用这个，比 `sharedBounds` 更贴）接到大号读数 | 中 | 文本两端字号差大，需 `scaleToBounds` |
| 5 | 第二层→第三层也变形 | 把导航行改成弦长宽度（开关行不动） | 中 | 破坏"胶囊尺寸统一" |
| 6 | 分区粘性小标题 | `TransformingLazyColumn` 的 sticky header | 中低 | 与共享元素叠加时的层级 |
| 7 | 顶部弧形时间 | `TimeText` 的 `ScreenScaffold` 槽位在 1.7.1 不渲染，改用 `CurvedText` 自绘 | 中 | Wear 的最强约定，值得补 |
| 8 | 退出设置页收场 | 整页收缩回底部月牙返回键（`sharedBounds` 到 `EdgeButton`） | 高 | 圆屏边界容易穿帮，不建议先做 |
| 9 | 动效统一 | `MaterialTheme(motionScheme = MotionScheme.expressive())` + 全用 `defaultSpatialSpec()` | 低 | 会改变所有已有动画的手感，需整体复测 |

推荐先做 **1 / 2 / 3 / 4**：四个都是"贴手感"的小改，不动布局，不碰滚动几何。5 与用户提的
第 2/3 条（行几何）在同一批里做。7 单独排一轮（要复测 384px 与 466px 两种屏幕）。8 先不做。

**0.0.0.292 追加 · 设置页按真机反馈重做：三层导航 + 复用 SilkyScroll**
- 结构：设置项 25 → **36 项 / 8 个分区**，三层（分区列表 → 分区 → 单项详情页）。三层共用
  `SettingsScreenScaffold`，于是返回键、滚动指示器、边距、表冠手感一致。
- 滚动/收边/入场**全部复用** `presentation/ui/scroll/SilkyScroll.kt`（`silkyRotary` + `CircleFit` + `silkyRow`）。
  试过自己写 `dispatchRawDelta` 与手动吸附，最终确认官方那条路才对；顺带发现**不能传
  `flingBehavior = snapFlingBehavior`** —— 它让列表的初始停靠位置忽上忽下（两次冷启动一次正常、
  一次把首项推到圆外），去掉后连续两次冷启动截图 hash 一致。
- 行几何：行高 **48dp 下限**（不是钉死）、行间距 **4dp**；导航行与开关行共用同一个下限。
  一屏从 2 条变成 3 条。
- 修「猛滚一下整片全黑再慢慢浮上来」：入场延迟原来是 `行号 × stagger`（第 20 行等 800ms），
  现在夹到首屏内，且**首屏之外的行不播入场动画**；入场由 tween 换成弹簧（`stiffness=MediumLow`）。
- 数值页表冠只调读数（`rotaryTarget = false` + `userScrollEnabled = false`），否则转一格既改值又滚列表。
- 选项页改成整行一个候选：`SettingsNavRow` 是"标题半列 + 取值半列"，会把 `deepseek-reasoner`
  截成 `deepse…`，两个模型在真机上看起来一模一样。
- 比例项（压缩阈值 / 播报音量）加 `percent` 标记，在一处换算成百分数；
  之前直接拼 `%` 显示成「0.65%」，量纲差 100 倍。
- 终端：行宽逐行按弦长推导（`TerminalGrid.rowWidthPx`），块内接于圆；`linesFor` 在 384px 屏给 8 行、
  466px 屏给 11 行；首尾两行用 10sp；光标跳过分区头。
- **两条未解**：① `ScreenScaffold` 的 `timeText` 槽位在 1.7.1 仍不渲染（传了 `TimeText()` 顶部仍空）；
  ② 官方 `EdgeButton` 只在列表"还能往上滚"时出现，所以第一层/第二层静止在顶部时没有底部返回键
  （返回走 `BackHandler` + 系统返回）。自绘常驻胶囊试过，会永久压住最后一行，已弃用。
- 判据：单测 **1119 条 0 红**（新增 `SilkyScrollTest` 13 条钉住错峰夹取、只首屏播动画、
  弦长/收边单调性、终端余数规则）。

## 0.6 上下文自管理（怎么用、边界在哪）
**已安装的插件：`@local/context-governor` v1.0.0**（2026-11-15 用户装）
- 位置：`~/.dsh/profiles/desktop/node_modules/@local/context-governor`，已进 profile 的 `dsh.profile.bundles`，
  自带 `cordis.patch.yml` 会把 `context-governor` 插进组合 —— 接线正确。
- 它注册一个 **`manage_context`** 工具，9 个 action：`view` / `usage` / `compact` / `set_persona` /
  `reset_persona` / `set_section` / `remove_section` / `set_variable` / `remove_variable` / `rollback`。
- 守卫：不可变内核提示、命名空间隔离（只能改人设覆盖/`governor:custom:*`/`governor_*` 变量）、
  作用域只在调用者 agent、输入限额、写前快照可回滚、**会话级不持久**。
- **本会话拿不到它**：`tools.manage_context` 不存在，`tool_activate` 回 `paged namespaces: (none)`。
  原因是工具面在会话启动时固定，而本会话是**恢复**出来的，早于插件安装。**需要开新会话**才会出现。
- 新会话第一次用它时按这个顺序验：`usage`（看占用）→ `view`（看人设/片段/变量）→ `compact`（压缩历史）。

**没有插件时也能做的两件事**（本会话实测）：
- `fact_register`：钉 ≤160 字的事实，随每步工作上下文投影，压缩也吃不掉；`revoke` 按 tag 撤销。
- 量自己的上下文压力：`~/.dsh/sessions/<workspace>/<session>/session.v4.jsonl.zstd` 的大小就是压力表 ——
  2026-11-15 22:07 本会话是 **38 MB / 163k 行**，这就是压缩一直在触发的原因。


**结论先说：现在我有 `manage_context` 了（2026-11-17 实测通过），但它压不动。**
实测矩阵（2026-11-17 00:55，全部真调用）：

| action | 结果 |
|---|---|
| `usage` | ✅ `~779412 routed tokens / 1339 surface nodes` |
| `view` | ✅ 列出人设 / 片段 / 变量 / 回滚快照数 |
| `set_variable` / `remove_variable` | ✅ 变量以 `{{governor_<名>}}` 引用 |
| `set_persona` / `reset_persona` | ✅ 覆盖人设；`rollback` 也能撤销 |
| `set_section` | ✅ 自定义片段可增删；保留名被拒（`harness:identity` → 正则拒绝，不崩） |
| `rollback` | ✅ 撤销一次编辑，快照数 2→1，人设回到部署默认 |
| **`compact`** | ❌ `compaction backend is not mounted in this composition; use the /compact command instead` |

**要压缩只能让用户发 `/compact` 命令**：梁神预设把 `compaction` 隔离在它自己的 agent realm 里，
插件从 `exec.agent.ctx.get("compaction")` 拿不到。

**插件状态是会话级**：中途 profile 重载后我设过的 persona / section / variable 全部清空（符合设计）。
装新插件会让**运行中的会话**短暂丢掉 `manage_context`（报 "unknown tool"），等重载完自动恢复；
但新装的插件本身不会进当前会话的工具面 —— **必须开新会话**。

**所以我的职责不是"按下压缩键"，而是让压缩无损：**

1. **唯一记忆源**：`docs/CONTEXT.md`。压缩后不能丢的东西必须落在这里，不留在聊天里。
2. **钉住不变量**：`fact_register` 最多 12 条，压缩后仍在眼前。
3. **控制工作集**：先 `grep` 定位再 `read` 窄区间；大日志只取尾部；不重复读同一文件。
4. **阶段边界主动总结**：一个任务收口就写进 CONTEXT / CHANGELOG，再开下一个任务。
5. **每轮自检**：三句话回答"硬约束是什么 / 当前 P0 是什么 / 版本号到哪"，答案必须来自仓库文件。
6. **想要更快的压缩**：开新会话即可 —— 只要 `docs/CONTEXT.md` 在，新会话直接接上。
> 我的行事准则写在 `docs/SELF.md`（用户可改）。开工先读它，再读下面。

## 1. 硬约束（违反即返工）

- **禁止任何横向拉伸/横向形变**；动画**只允许缩小**（等比，`scaleX == scaleY`）。
- M3E 卡片**不得相互重合**：静态卡间距 8dp，实测每张卡独立、间隙 16px@2x。
- 默认气泡档的像素要守住：改它之前先问用户（渐变实验已备好，见 `docs/PERF-0.05.md`）。
- 设置页行文案始终"左值右值两槽"（有守卫测试）；调色板上限 14 token。
- 所有交付必须**真机验证**，不能用"编译通过"代替交互验收。

## 2. 版本与发布节奏（用户 2026-11-14 新规）

- 内部版本四位：`0.0.0.x`，每次内部更新**只递增最低位**。
- 每累计 **10** 个内部版本，才做一次对外发布（GitHub release + 控制台说明 + 完整回归）。
- 每 **100** 个内部版本做一次信息架构 / 视觉系统复审；之后继续，不停工。
- 历史：0.04→0.11-beta 是旧的三位节奏（已发布 7 个），从 `0.0.0.1` 起切到新规。

## 3. 已定决策（不要再问第二遍）

| 主题 | 决定 |
|---|---|
| 大卡片档 | 官方 Wear M3 `Card`，一行一张；根页每卡一个 lazy item；不开 autoCentering |
| 边缘缩放 | `CardEdgeZoom`：屏心 1.0，**`MinScale = 1.00f` 即只淡出不缩放**（alpha 走官方曲线）；库的 scalingParams 保持平坦。若要真缩到 0.70 得先解开与 §1「禁止横向形变」的冲突，属未做 |
| 品牌识别 | `BrandId.fromEndpoint`：host 优先、模型名兜底、都不中 → `UNKNOWN` 统一兜底 |
| 两套资产 | 品牌矢量 `brand_*_mark`（res/drawable）与点阵拟人 `BrandCharacters`（代码内位图）互不复用 |
| 页标题 | 卡片档里标题与 hero 标签同句时**不画标题**（`SettingsTextLayout.shouldRenderPageHeader`） |
| 系统卡 | 根页「系统」hero 报 `BuildConfig.VERSION_NAME` |
| 命名对照（2026-11-15） | 界面「网页控制台」= 枚举 `REMOTE_CONSOLE`；文档与提交信息一律用界面名 |
| 命名对照（2026-11-15） | 界面「网页控制台」= 枚举 `REMOTE_CONSOLE`；文档与提交信息一律用界面名 |
| 圆环规则（用户 01:15 拍板） | **每张卡都有环**；没数据也画轨道（"就算没有，也得在旁边塞点东西"） |
| 返回控件（用户 01:15 拍板） | 选 **②跟着列表滚走**（返回钮进列表内容，滚下去就滚出去；下拉退出手势仍常驻） |
| 字体过扁 | 用户 01:15 表示**现在没有**这个问题，本条关闭 |
| 设置 IA 三问（子代理 A1-A3） | A1 取 4 分区（不改结构守卫）；A2 新增 20 项仅本机（PortableKeys 仍 40）；A3 不开放给控制台（计数不变） |

## 4. 当前阶段与待办

> **2026-11-19 更正**：下面这一整节是 0.0.0.4x 时期的历史待办，其中 12 条已经收口（返回控件已改成"跟着列表滚"、
> 字体问题用户已关闭、圆环规则已拍板、验收矩阵已落盘 §2.5–2.7、控制台 10 页 63 行、风格已 6 套、设置项 20/20、Lux 终端已上线）。
> 只有**行高版式手术**和**验收矩阵三行**还活着，见 `docs/HANDOFF.md` §0.5 与 `docs/DECISIONS-PENDING.md`。
> 保留原文是为了让后来人看到"当时是怎么想的"，**不要再照着勾**。

**P0（正确性，优先）**
- [ ] M3E 卡片"相互重合"：静态实测无重叠（间隙 16px@2x），**待用户指出页面/条件**；疑点是入场动画期间的行位移
- [ ] 返回控件不随列表滚动
- [ ] 设置页字体"过扁"

**P1（验收与规则）**
- [ ] 页面 × 输入方式（表冠 / 手势 / 磁滑）× 预期结果 的验收矩阵，覆盖列表、子页、对话、审批、控制台
- [ ] 统一圆环指示器规则（**待用户拍板**：每卡至少一个 vs 最多一个）
- [ ] 采用官方 M3 Expressive 触觉反馈语义（Motion Physics / 触觉章节）

**P2（视觉系统）**
- [ ] 连续列表 / 主气球重构；品牌图与视觉重心
- [ ] 把 `docs/DESIGN-SPEC.md` 落到四套风格上（Claude/高端 Agent 视觉体系，**"cloud"语境待确认**）

**P3（功能）**
- [ ] 完善手机控制台
- [ ] 设置页扩到 **5** 种风格
- [ ] 新增 **20** 个设置子页 + 20 个真实可调、可持久化、被业务消费的设置项（禁止空页/无效开关）
- [ ] 极轻量 "Lux" 终端（形态先调研再定）

## 5. 已知环境坑（省时间）

- 没有 shell 工具：一律 `run_code` + `node:child_process.spawnSync`；gradle 必须显式给全 env（见 HANDOFF）。
- `adb` 的 server/forward 会掉：每次重新 `start-server` + `forward`。
- 进设置页：聊天页从底部上滑（列表长时要多滑几次到底再上滑）。
- `git push` 常被 reset：`-c http.curloptResolve=github.com:443:<ip>`，ip 轮换（113/112/114/116/121）。
- 抓网页：`node docs/tools/read-url.mjs <url> [chars]`（headless Edge + CDP，JS 站也能读）；
  非 JS 站可直接 `curl --ssl-no-revoke`。**developer.android.com 与 *.appspot.com 在本机网络不可达**。
- 批量脚本改代码后必须用**运行时值**验证；过滤行不要用会撞到合法标识符的子串（踩过：`SubPageHeader` 撞 `SubPageHeaderTopPadding`）。

## 0.0.1 压缩后恢复卡（2026-11-18，写给下一个我）

**当前状态**：内部版 `0.0.0.68`；测试 1305 条 / 191 套件 / 0 红。
**主线**：设置页 6 套风格，其中官方两套（M3_LIST / M3_TRANSFORM）已经走 `TransformingLazyColumn`
+ 官方 `SplitSwitchButton` / `RadioButton` / `Slider`，其余四套仍是旧实现 + 槽位表声明。

**三个已知卡点（别重复试错）**
1. ~~`HAIRLINE_FLAT` 不套卡的分支没生效~~ **已修好并真机验证（0.0.0.70）**；真相是我当时看错了风格。原记录：：给 `SettingsGroupCard` 加了非卡外壳直通的判断，
   编译过、装到表上，截图仍是圆角卡（当时 prefs 已是 SQUARE）。改动已回滚。
   下轮先查：根页的卡壳是不是还有第二个来源（`SettingsStyleCards.kt` 的 `SettingsM3Card`），
   以及 `SettingsStylePolicy.current()` 在 `SettingsGroupCard` 里读到的是不是最新风格值。
2. 巡检/实测探针**依赖坐标点击，不可靠**：`tapped=false` 证明点击没发生；换触摸滑动更糟（已回滚）。
   下轮改 instrumentation：`UiDevice.findObject(By.text("模型参数")).click()`。
3. `stale 假绿` 教训：源码扫描型测试的锚点一改就失效（`substringAfter` 找不到会返回整个文件）。
   改可见性或搬文件时，必须同步改锚点，否则断言恒真。

**别做的事**：不要再用"数表冠格数"驱动滚动；不要再猜测坐标；不要在没真机验证前声称风格修好。
## 0.0.2 六套风格实测总表（2026-11-18，0.0.0.72）

| 风格 | 外壳槽位 | 真机 | 证据 |
|---|---|---|---|
| BALLOON 气泡 | CARD_GROUP（一组一张卡） | ✅ 一致 | `style-balloon-root.png` |
| SQUARE 方角 | HAIRLINE_FLAT（无卡+线） | ✅ 一致 | `style-square-hairline.png` |
| GOOGLE_CARD 大卡片 | CARD_EACH（一行一张） | ✅ 一致 | `style-googlecard-root.png` |
| TERMINAL 终端 | HAIRLINE_FLAT + 等宽 + `> ` | ✅ 一致 | `style-terminal-root.png` |
| M3_LIST 官方列表 | PLAIN（官方胶囊） | ✅ 一致 | `m3list-tools-open.png` |
| M3_TRANSFORM 官方转场 | PLAIN + **行转场未接线**（`transformRows` 形参已声明但函数体未使用，见 `SettingsShared.kt` 的 TODO 0.0.0.62） | ⚠️ 外观与 M3_LIST 相同 | `m3transform-scrolled.png` |

**一处共性缺陷（待用户拍板）**：根页叠层时钟与首行内容在 y≈10..30 重叠，六套都有
（24dp 上边距只够让开遮罩，不够让开钟带）。三个改法见 `docs/UI-STYLES.md` 末节。

**下一步优先级**
1. 时钟重叠的三个改法等用户选一个（它不是审美小事：现在是真的字叠字）。
2. 设置项实测剩余三页 + 15 页巡检：改用 instrumentation 节点点击，别再数表冠格数。
3. 官方两套的 `SettingsM3List.kt` 仍是"未接线但有文件"，可以考虑删掉死文件或正式接入。
## 0.0.3 三十轮（0.0.0.53 → 0.0.0.82）到底做成了什么

**已交付、有真机证据**
1. **六套风格**：气泡 / 方角 / 大卡片 / 终端 / 官方列表 / 官方转场。
   每套都有截图，并按"槽位声明 vs 真机表现"逐项核对（`docs/UI-STYLES.md` §7）。
   官方两套走 `TransformingLazyColumn` + `SplitSwitchButton` / `RadioButton` / `Slider`，转场档带官方行转场。
2. **方角/终端不再套卡**（发丝线外壳生效），**根页时钟滚动淡出**（修掉六套共同的叠字缺陷，2 条守卫）。
3. **15 页巡检 15/15**（`docs/tools/sweep-pages.mjs`）——HANDOFF §0.5 第①条收口。
4. **0.0.0.80 发布点自检 7/7**，tag `v0.0.0.80` 已推送。
5. 清理：删 `SettingsStyleM3List.kt`（352 行未接线重复实现）、删死分支、`SettingsShared.kt` 从 2236 → ~1750 行。

**明确没做成（别当成做完了）**
- **设置项功能实测**：只有 6 个键可信（工具页三个开关 + `security_mode` + `settings_style`）。
  `sweep-settings.mjs` 已标注"不可用于结论"，要真结论必须换 instrumentation。
- **等用户拍板的四件事**（都不许擅动）：
  ① 大卡片档长副标题在 176dp 折行（放宽到 216dp / 单行省略 / 保持折行）；
  ② 行高 1.42 版式手术（要按 DESIGN-SPEC 顺序，先改 `ApprovalBandMetricsTest` 推导）；
  ③ 官方 `Slider` 在 176dp 里轨道只剩 ~52dp，够不够用；
  ④ 时钟重叠的另两个方案（抬边距 / 只抬大卡片档）——现在用的是"滚动淡出"。

**下一轮第一件事**：`git push`（本地可能领先）；然后按上面"等用户拍板"清单去问，不要自己选。
## 0.6.1 `manage_context compact` 为什么永远失败（2026-11-18 查明）

**结论：不是插件配置错，是它要的那个服务在这个组合里根本不存在。**

插件代码 `@local/context-governor/index.js`：

```js
function resolveService(agentCtx, name) {
  for (const candidate of [agentCtx, pluginCtx]) {
    const service = candidate?.get?.(name);   // 只查 agent 面 + 插件面
    if (service) return service;
  }
  return undefined;
}
// compactAction 里：
const compaction = resolveService(agentCtx, "compaction");
if (!compaction) return bad("compaction backend is not mounted in this composition; use the /compact command instead.");
// 用到的 API：compaction.compactRegion(start, end, agent, signal)
```

而梁神预设的 agent 组合（`@linxin666/dsh-liangshen/presets/liangshen/agent.cordis.yml`）里是：

```yaml
- id: compaction            # 一个开关型条目（compaction: true）
- id: compaction-basic      # @deepseek-ai/dsh-compaction-basic
- id: command-compact       # @deepseek-ai/dsh-command-compact   ← /compact 命令就是它
- id: compaction-tool-result-pruner
```

也就是说：**命令路径存在（所以 `/compact` 能用），但插件要的 `compaction` 服务对象没有暴露在
`agentCtx` / `pluginCtx` 这两层上**，`compactRegion` 这个 API 在本机安装包目录里也没搜到。
所以那句报错是**事实陈述**，不是插件写错了。

**两条修法（都需要动别人的东西，所以停在这里等你）**
1. 改插件：把 `compact` 从"调服务"改成"调命令"（等价于替你发 `/compact`），或沿着 ctx 父链再找几层。
   插件是本地链接（`D:\nfc isc\context-governor`），改完要重载。
2. 改预设：让梁神预设把 `compaction` 服务暴露到 agent 面。风险更高（影响所有 agent 行为）。

**现状（2026-11-18 更新）**：压缩我自己就能触发 —— `manage_context({action:"compact"})` 现在会**排队到本轮结束后执行**
（用户 2026-11-18 换掉了插件版本）。所以"想压就压"不再是禁区，也不该再靠反复试点那个按钮来验证。
不再需要用户手动发 `/compact`，也不必为了压缩而中断本轮工作。