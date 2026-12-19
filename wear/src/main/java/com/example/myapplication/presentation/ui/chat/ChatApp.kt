package com.example.myapplication.presentation.ui.chat

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.example.myapplication.agent.AgentPreferences
import com.example.myapplication.agent.SettingsChangeBus
import com.example.myapplication.agent.AgentToolRegistry
import com.example.myapplication.agent.remote.ConsoleBridge
import com.example.myapplication.presentation.ChatViewModel
import com.example.myapplication.presentation.ExternalPrompt
import com.example.myapplication.presentation.ui.OnboardingScreen
import com.example.myapplication.presentation.ui.scroll.LocalRotaryGain
import com.example.myapplication.presentation.ui.settings.LocalAnimationsEnabled
import com.example.myapplication.presentation.ui.settings.SettingsHost
import com.example.myapplication.presentation.ui.settings.SettingsSectionId

/** 页面切换的淡入淡出时长（与设置页原先的遮罩节奏一致）。 */
import androidx.compose.runtime.CompositionLocalProvider
import com.example.myapplication.presentation.ui.theme.Wear
import com.example.myapplication.presentation.ui.theme.WearMaterialTheme
import com.example.myapplication.voice.AudioRecordWavCapture
import com.example.myapplication.voice.VoiceAsrGateway
import com.example.myapplication.voice.VoiceInputManager

/** 页面切换的淡入淡出时长。 */
private const val SettingsScreenVeilMs = 100

enum class AppScreen {
    ONBOARDING,
    MAIN,
    SETTINGS
}

/**
 * 应用根容器：三个页面的切换、点阵密度与省电偏好的回写、语音引擎的生命周期都留在这里。
 * 聊天页只做展示与回调，状态全部来自 [ChatViewModel]。
 */
@Composable
fun KronoApp(
    viewModel: ChatViewModel,
    preferences: AgentPreferences,
    toolRegistry: AgentToolRegistry,
    externalPrompt: ExternalPrompt? = null,
    onClearExternalPrompt: () -> Unit = {}
) {
    val context = LocalContext.current

    val voiceInputManager = remember {
        VoiceInputManager(context, VoiceAsrGateway(capture = AudioRecordWavCapture(context)))
    }

    var currentScreen by remember {
        mutableStateOf(if (preferences.hasCompletedOnboarding) AppScreen.MAIN else AppScreen.ONBOARDING)
    }

    var liveSpacingDp by remember { mutableFloatStateOf(preferences.matrixSpacingDp) }

    // R2-1 设置深跳：空态「配置连接」入口要从连接分区进设置，普通手势/抽屉入口回根页。
    // 每次入口点击都先写这里再切屏；手势与抽屉入口写 null，不会把上一次的深跳目标带过去。
    var settingsInitialSection by remember { mutableStateOf<SettingsSectionId?>(null) }

    // 网页控制台改设置后，界面必须立刻跟上：版本号一变就重读偏好
    val settingsRevision by SettingsChangeBus.revision.collectAsState()

    // 网页端改设置会 bump 这个 revision：之前只有 animationsEnabled 读了它，
    // 点阵网格间距等字段仍然是 remember 一次的快照，网页改完必须杀进程才生效。
    LaunchedEffect(settingsRevision) {
        if (settingsRevision > 0L) {
            liveSpacingDp = preferences.matrixSpacingDp
            viewModel.syncCompactMode(preferences.compactMode)
            viewModel.pruneExpiredSessionsAsync()
            // 「重看新手引导」把"已看过"置回 false 后必须跟着切屏：currentScreen 是 remember
            // 首启读一次的快照，不在这里改就得杀进程才看得到引导页。
            // 引导页自己收尾时会把它置回 true，那一跳不会再触发切屏。
            if (!preferences.hasCompletedOnboarding) currentScreen = AppScreen.ONBOARDING
        }
    }

    DisposableEffect(viewModel) {
        ConsoleBridge.onCompactNow = { viewModel.compactNowForConsole() }
        onDispose {
            ConsoleBridge.onCompactNow = null
        }
    }

    DisposableEffect(Unit) {
        toolRegistry.onMatrixDensityChange = { spacing ->
            liveSpacingDp = spacing
            preferences.matrixSpacingDp = spacing
        }
        onDispose {
            voiceInputManager.destroy()
        }
    }

    // 动画开关与表冠增益必须包住三个屏幕：之前只包 MAIN，设置页与引导页拿不到这些 local。
    CompositionLocalProvider(
        LocalAnimationsEnabled provides remember(settingsRevision) {
            preferences.animationsEnabled
        },
        LocalRotaryGain provides remember(settingsRevision) {
            preferences.rotaryScrollGain
        },
    ) {
        WearMaterialTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Wear.Palette.Bg)
        ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout))
        ) {
        val animateScreens = LocalAnimationsEnabled.current
        AnimatedContent(
            targetState = currentScreen,
            transitionSpec = {
                when {
                    !animateScreens -> fadeIn(tween(0)).togetherWith(fadeOut(tween(0)))
                    // 进入设置：容器只做一层极轻淡入盖住切换，逐行浮动由 SettingsScreen 内部按行播放
                    targetState == AppScreen.SETTINGS ->
                        fadeIn(tween(SettingsScreenVeilMs))
                            .togetherWith(fadeOut(tween(SettingsScreenVeilMs)))
                    // 离开设置：设置页已先把各行逐行沉出，这里只需要一层很短的淡出盖住切换瞬间，
                    // 目标屏保持它原有的入场（主界面入场未改）
                    initialState == AppScreen.SETTINGS ->
                        (slideInVertically(Wear.Motion.page()) { -it / 5 } + fadeIn(Wear.Motion.base()))
                            .togetherWith(fadeOut(tween(SettingsScreenVeilMs)))
                    else ->
                        (slideInVertically(Wear.Motion.page()) { -it / 5 } + fadeIn(Wear.Motion.base()))
                            .togetherWith(slideOutVertically(Wear.Motion.page()) { it } + fadeOut(Wear.Motion.base()))
                }
            },
            label = "screenTransition"
        ) { screen ->
            when (screen) {
                AppScreen.ONBOARDING -> {
                    OnboardingScreen(
                        preferences = preferences,
                        onFinish = {
                            liveSpacingDp = preferences.matrixSpacingDp
                            currentScreen = AppScreen.MAIN
                        }
                    )
                }

                AppScreen.SETTINGS -> {
                    BackHandler {
                        liveSpacingDp = preferences.matrixSpacingDp
                        currentScreen = AppScreen.MAIN
                    }
                    // 设置页两套外观（M3E / 终端），见 docs/HANDOFF.md §5。
                    // 数据与写回都在 ui/settings/SettingsSpec.kt + SettingsStore.kt，两套外壳只负责画。
                    CompositionLocalProvider(
                        LocalAnimationsEnabled provides remember(settingsRevision) {
                            preferences.animationsEnabled
                        }
                    ) {
                        SettingsHost(
                            onBack = {
                                liveSpacingDp = preferences.matrixSpacingDp
                                currentScreen = AppScreen.MAIN
                            },
                            initialSection = settingsInitialSection
                        )
                    }
                }

                AppScreen.MAIN -> {
                    // 动画开关的唯一注入点：点阵、底栏、审批浮层、输入弹窗都只读这个 local，
                    // 于是"关掉动效"是一件全局的事，不会各页各开关一半生效。
                    CompositionLocalProvider(
                        LocalAnimationsEnabled provides remember(settingsRevision) {
                            preferences.animationsEnabled
                        }
                    ) {
                        ChatScreen(
                            viewModel = viewModel,
                            preferences = preferences,
                            voiceInputManager = voiceInputManager,
                            liveSpacingDp = liveSpacingDp,
                            onOpenSettings = {
                                settingsInitialSection = null
                                currentScreen = AppScreen.SETTINGS
                            },
                            onOpenConnectionSettings = {
                                settingsInitialSection = SettingsSectionId.CONNECTION
                                currentScreen = AppScreen.SETTINGS
                            },
                            externalPrompt = externalPrompt,
                            onClearExternalPrompt = onClearExternalPrompt
                        )
                    }
                }
            }
        }
        }
        }
        }
    }
}
