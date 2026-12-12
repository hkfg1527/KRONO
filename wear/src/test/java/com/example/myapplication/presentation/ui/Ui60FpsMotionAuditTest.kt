package com.example.myapplication.presentation.ui

import com.example.myapplication.presentation.ui.chat.MetaballFieldMath
import com.example.myapplication.presentation.ui.settings.PillHeaderMorphMath
import com.example.myapplication.presentation.ui.settings.SettingsContainerTransform
import com.example.myapplication.readProjectFile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 60fps 纯文本 UI 动效帧轨迹审计 + 全局视觉/交互缺陷 TDD 红灯套件。
 *
 * 无需录制真机视频，直接在 JVM 上以 16.6667ms（60Hz）步长仿真弹簧物理与像素包络，
 * 并锁定以下必须解决的 UI 缺陷（初跑全红、修复后全绿）：
 * 1. 设置子菜单单胶囊变形：禁止 clamp 杀掉位置弹簧回弹、禁止 88dp 假下限截停短标题、禁止 fit=false 关掉双模曲线；
 * 2. 主界面与 TopClockBar：移除列表顶部 DstIn 黑带硬裁剪与 ScrollFollow 镜头，主界面列表接入双模曲线；
 * 3. 底部熔球与右翼卡片：收紧 bloated 1.34f 熔球核比例到精悍液桥、Orb<->底栏做容器变形、右翼抽屉改为 M3E 悬浮卡片；
 * 4. 全局 Monet 刷新、新手引导点阵/色块重构、设置细节页（模型防三连叠 / 供应商新增 / 去冲突与本地化）。
 */
class Ui60FpsMotionAuditTest {

    data class Frame60(
        val frameIndex: Int,
        val timeMs: Float,
        val progress: Float,
        val clampedProgress: Float,
    )

    companion object {
        private const val FrameDtMs = 1000f / 60f

        /**
         * 精确二阶欠阻尼弹簧积分器（与 Compose SpringFloatSpec 解析解等价）：
         * 供纯文本 60fps 帧轨迹审查使用。
         */
        fun simulateSpringFrames(
            start: Float,
            target: Float,
            dampingRatio: Float,
            stiffness: Float,
            maxFrames: Int = 60,
        ): List<Frame60> {
            val omegaN = sqrt(stiffness)
            val delta = target - start
            val frames = ArrayList<Frame60>(maxFrames + 1)
            for (i in 0..maxFrames) {
                val tSec = (i * FrameDtMs) / 1000f
                val value = if (abs(delta) < 1e-6f) {
                    target
                } else if (dampingRatio < 1f) {
                    val omegaD = omegaN * sqrt(1f - dampingRatio * dampingRatio)
                    val decay = exp(-dampingRatio * omegaN * tSec)
                    val c = dampingRatio * omegaN / omegaD
                    target - delta * decay * (cos(omegaD * tSec) + c * sin(omegaD * tSec))
                } else {
                    val decay = exp(-omegaN * tSec)
                    target - delta * decay * (1f + omegaN * tSec)
                }
                frames += Frame60(
                    frameIndex = i,
                    timeMs = i * FrameDtMs,
                    progress = value,
                    clampedProgress = value.coerceIn(0f, 1f),
                )
            }
            return frames
        }

        fun formatTrajectorySummary(label: String, frames: List<Frame60>): String {
            val peak = frames.maxOf { it.progress }
            val trough = frames.minOf { it.progress }
            val sample = frames.filter { it.frameIndex % 4 == 0 || it.frameIndex <= 3 }
                .joinToString(" -> ") { f ->
                    "f${f.frameIndex}(${String.format("%.1fms", f.timeMs)}):p=${String.format("%.3f", f.progress)}"
                }
            return "[$label] peak=${String.format("%.3f", peak)} trough=${String.format("%.3f", trough)} | $sample"
        }
    }

    @Test
    fun spring60FpsTrajectoryProducesExpressiveOvershootOnForwardAndReturn() {
        val enterFrames = simulateSpringFrames(
            start = 0f,
            target = 1f,
            dampingRatio = SettingsContainerTransform.MorphDampingRatio,
            stiffness = SettingsContainerTransform.MorphStiffness,
        )
        val returnFrames = simulateSpringFrames(
            start = 1f,
            target = 0f,
            dampingRatio = SettingsContainerTransform.MorphDampingRatio,
            stiffness = SettingsContainerTransform.MorphStiffness,
        )
        println(formatTrajectorySummary("SettingsEnter60fps", enterFrames))
        println(formatTrajectorySummary("SettingsReturn60fps", returnFrames))

        assertTrue("入场 60fps 轨迹必须产生轻微表达性过冲 (>1.005)", enterFrames.any { it.progress > 1.005f })
        assertTrue("退场 60fps 轨迹必须产生轻微表达性回弹 (< -0.005)", returnFrames.any { it.progress < -0.005f })
    }

    @Test
    fun settingsMorphPreservesSpringPositionAndExactShortTitleWrapAndDualCurves() {
        val containerSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsContainerTransform.kt")
        val settingsScreenSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3ESettingsScreen.kt")

        assertFalse(
            "SinglePillMorphOverlay 不可写死 88.dp 下限截停短标题（必须贴合目标真实文字胶囊宽度）",
            containerSource.contains("88.dp.toPx()"),
        )
        assertFalse(
            "SinglePillMorphOverlay 的中心坐标与宽度不能直接用 clamped p 抹掉 M3E 弹簧回弹，应保留安全弹性曲线",
            containerSource.contains("val centerX = start.center.x + (targetCenter.x - start.center.x) * p") &&
                containerSource.contains("val centerY = start.center.y + (targetCenter.y - start.center.y) * p"),
        )
        assertFalse(
            "M3ESectionsPage 不可用 fit = false 整体关闭设置主列表的触摸/表冠双模缩放曲线",
            settingsScreenSource.contains("SettingsRowFrame(index = index + 1, motion = motion, fit = false)"),
        )
    }

    @Test
    fun homeRemovesTopBlackDstInClipAndScrollFollowAndAppliesDualCurve() {
        val listSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ConversationList.kt")
        val chatSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")

        assertFalse(
            "ConversationList 不可使用 BlendMode.DstIn + Transparent 顶带整块裁剪滚动文字与时钟区",
            listSource.contains("BlendMode.DstIn"),
        )
        assertTrue(
            "ConversationList 必须使用 Google 官方 TransformingLazyColumn + SurfaceTransformation 滚动，停止卡片诡异缩放",
            listSource.contains("TransformingLazyColumn") && listSource.contains("SurfaceTransformation"),
        )
        assertFalse(
            "ConversationList 应移除自定义的 CircleFit / silkyEdgeFade 缩放，交给官方 Wear M3 滚动",
            listSource.contains("CircleFit") || listSource.contains("silkyEdgeFade"),
        )
        assertFalse(
            "ChatScreen 应彻底移除干扰手势的 ScrollFollow 阅读镜头自动追焦逻辑",
            chatSource.contains("ScrollFollow.shouldFollow"),
        )
    }

    @Test
    fun metaballProportionsStayCrispAndRightWingUsesFloatingCardTransform() {
        val midStretch = MetaballFieldMath.evaluate(
            centerX = 240f,
            centerY = 360f,
            orbBaseRadiusPx = 52f,
            wingBaseRadiusPx = 38f,
            wingMaxOffsetPx = 98f,
            leftProgress = 0.45f,
            rightProgress = 0.45f,
            leftBeadProgress = 0f,
            rightBeadProgress = 0f,
            animationsEnabled = true,
        )
        assertTrue(
            "熔球 SMOOTH_K_RATIO 不应膨胀到 1.34×（会把主球与侧翼融成臃肿大球），应在 [0.65, 0.96] 区间（实得 ${midStretch.smoothK / 52f}）",
            midStretch.smoothK in (52f * 0.65f)..(52f * 0.96f),
        )

        val drawerSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/SessionDrawer.kt")
        assertTrue(
            "SessionDrawer 必须采用右翼展开至全屏 M3 容器变形（rightWingStartRectDp -> full-screen），而非旧侧栏或窄框",
            drawerSource.contains("WingContainerTransformMath.rightWingStartRectDp") && drawerSource.contains("fillMaxSize"),
        )
    }

    @Test
    fun globalMonetRefreshAndOnboardingDotMatrixAndSettingsRefinementsPresent() {
        val monetSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/theme/MonetAccent.kt")
        val chatAppSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/ChatApp.kt")
        val detailSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt")
        val settingsScreenSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/M3ESettingsScreen.kt")
        val onboardingSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/OnboardingScreen.kt")

        assertTrue(
            "MonetAccent 必须提供主动刷新/失效机制，禁止进程内一次性缓存写死",
            monetSource.contains("fun invalidate(") || monetSource.contains("fun refresh("),
        )
        assertTrue(
            "WearAgentApp 根部必须以 WearMaterialTheme 包裹全站三页（引导/主页/设置）",
            chatAppSource.contains("WearMaterialTheme"),
        )
        assertFalse(
            "M3EDetailPages 不得残留硬编码英文按钮/文案（如 Tool call / Confirm clear memory）",
            detailSource.contains("\"Tool call\"") || detailSource.contains("\"Confirm clear memory?\""),
        )
        assertTrue(
            "M3EDetailPages 必须在供应商列表支持手表端新增/保存当前配置为供应商",
            detailSource.contains("onAddProvider") || detailSource.contains("onCreateProvider") || detailSource.contains("createProvider"),
        )
        assertTrue(
            "M3ESettingsScreen 连接分区必须收敛叠罗汉的三行模型入口为统一入口或合并流",
            settingsScreenSource.contains("consolidatedM3eItems") || detailSource.contains("M3EModelHubPage"),
        )
        assertTrue(
            "OnboardingScreen 必须接入点阵渲染与 M3E 几何色块动画编排",
            onboardingSource.contains("OnboardingMatrixBackdrop") || onboardingSource.contains("ColorBlockCluster"),
        )
    }

    @Test
    fun settingsPillsMatchHeaderCornersAndRetractHasNoPostMergeOrbPulse() {
        val layoutSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsLayout.kt")
        val metaballSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/chat/MetaballLayer.kt")
        val bottomSource = readProjectFile("src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt")

        assertTrue(
            "SettingsNavRow 必须明确使用 RoundedCornerShape(percent = 50)，消除飞入终帧圆形跳方角",
            layoutSource.contains("RoundedCornerShape(percent = 50)"),
        )
        assertTrue(
            "卫星珠不能让已淡出的桥重新点亮，绘制透明度必须直接取翼位移曲线",
            metaballSource.contains("val dissolve = MetaballLayerAlpha.layerAlpha(") &&
                !metaballSource.contains("beadTailAlpha"),
        )
        // 主人真机反馈："融球快结束的时候主球还会弹一下"。那一"弹"就是收起方向启动的
        // orbImpact（560ms tween 脉冲）：合拢瞬间它还在改主球 scale，所以机制整体删除。
        // 旧断言是反向的（"orbImpact 必须与两翼收回并行触发"），此处替换成新规则：
        val bottomCode = cleanCode(bottomSource)
        assertFalse(
            "收起方向不许再有受击微弹：orbImpact 通道（560ms tween 脉冲，合拢之后仍会改主球尺寸）已删除，不许回来",
            bottomCode.contains("orbImpact"),
        )
        assertFalse(
            "收起方向不许有任何在合拢之后仍会改变主球尺寸的时间轴脉冲通道：impactScale 已删除",
            bottomCode.contains("impactScale"),
        )
        assertFalse(
            "合拢瞬间的触发阈值（it <= 0.36f）属于已删除的受击脉冲，不许回来",
            bottomCode.contains("it <= 0.36f"),
        )
        assertTrue(
            "主球 scale 复合必须只剩按压/录音回弹 orbScaleAnim × 几何量 idleRestBoost（连续量，不是时间脉冲）",
            bottomCode.contains("scaleX = orbScaleAnim.value * idleRestBoost") &&
                bottomCode.contains("scaleY = orbScaleAnim.value * idleRestBoost"),
        )
    }

    /** 去注释：守护断言不许被实现注释里的字面量骗绿。 */
    private fun cleanCode(source: String): String =
        source
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), " ")
            .replace(Regex("//[^\\n]*"), " ")
}
