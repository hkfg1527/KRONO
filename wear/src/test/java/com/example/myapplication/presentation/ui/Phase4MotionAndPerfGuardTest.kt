package com.example.myapplication.presentation.ui

import android.app.Application
import com.example.myapplication.agent.ChatSession
import com.example.myapplication.agent.session.SessionStore
import com.example.myapplication.presentation.ChatViewModel
import com.example.myapplication.presentation.FakeAgentGateway
import com.example.myapplication.readProjectFile
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4 帧率、重组、主线程 I/O 与动画连续性守护。
 */
class Phase4MotionAndPerfGuardTest {

    @Test
    fun metaballAndTopClockCacheBrushesOutsideFrameLoops() {
        val metaball = cleanCode("src/main/java/com/example/myapplication/presentation/ui/chat/MetaballLayer.kt")
        assertFalse(
            "MetaballLayer 不得在每帧 Canvas draw 中重复 new ShaderBrush",
            metaball.contains("drawRect(brush = ShaderBrush(")
        )
        assertTrue(
            "MetaballLayer 必须在 remember 中缓存 ShaderBrush(shaderState)",
            metaball.contains("remember(shaderState)") && metaball.contains("ShaderBrush(shaderState)")
        )

        val clock = cleanCode("src/main/java/com/example/myapplication/presentation/ui/TopClockBar.kt")
        assertTrue(
            "TopClockBar 必须 remember 顶部渐变遮罩，避免每秒跳秒重组时重建 Stops 列表与 Brush",
            clock.contains("remember") && clock.contains("Brush.verticalGradient")
        )
        assertFalse(
            "TopClockBar 不得直接在 Modifier.background(...) 内联构造 Brush.verticalGradient",
            clock.contains(".background(\n                    Brush.verticalGradient(") ||
                clock.contains(".background(Brush.verticalGradient(")
        )
    }

    @Test
    fun frostedGlassComponentsUseGraphicsLayerRotationAndRespectAnimationsFlag() {
        val frosted = cleanCode("src/main/java/com/example/myapplication/presentation/ui/FrostedGlassComponents.kt")
        assertFalse(
            "FrostedGlassComponents 不得使用 Modifier.rotate(...) 触发修饰符重排，必须使用 graphicsLayer { rotationZ }",
            frosted.contains(".rotate(")
        )
        assertTrue(
            "FrostedGlassComponents 必须通过 graphicsLayer 写入 rotationZ",
            frosted.contains("rotationZ =")
        )
        val springToolIdx = frosted.indexOf("fun SpringColoredToolPill(")
        assertTrue(springToolIdx >= 0)
        val springToolBody = frosted.substring(springToolIdx)
        assertTrue(
            "SpringColoredToolPill 必须消费 LocalAnimationsEnabled.current 并在关闭动效时停止无限脉冲与弹簧耗时",
            springToolBody.contains("LocalAnimationsEnabled.current") &&
                springToolBody.contains("if (animationsEnabled && isExecuting)")
        )
    }

    @Test
    fun bottomInteractiveBlockCachesOrbPathAndAvoidsPerMoveCoroutineLaunch() {
        val bottom = cleanCode("src/main/java/com/example/myapplication/presentation/ui/BottomInteractiveBlock.kt")
        assertFalse(
            "BottomInteractiveBlock 不得在每帧 drawBehind 内 new Path()",
            bottom.contains("val band = Path()")
        )
        assertTrue(
            "BottomInteractiveBlock 必须 remember { Path() } 并在绘制前 rewind()",
            bottom.contains("remember { Path() }") && bottom.contains(".rewind()")
        )
        val approvalIdx = bottom.indexOf("private fun ApprovalTrack(")
        assertTrue(approvalIdx >= 0)
        val approvalBody = bottom.substring(approvalIdx)
        assertFalse(
            "ApprovalTrack 拖动手势每帧不得 scope.launch { dragProgress.snapTo(...) } 分配协程，应通过单 Channel 合流",
            Regex("""scope\.launch\s*\{\s*dragProgress\.snapTo\(\s*nextProgress""").containsMatchIn(approvalBody)
        )
    }

    @Test
    fun chatViewModelRunsPersistenceOffMainThreadAndChatScreenAvoidsRedundantTheme() {
        val vm = cleanCode("src/main/java/com/example/myapplication/presentation/ChatViewModel.kt")
        assertTrue(
            "ChatViewModel 必须支持注入 ioDispatcher（生产默认 Dispatchers.IO），将 SessionStore.save 移出主线程",
            vm.contains("ioDispatcher") && vm.contains("Dispatchers.IO") && vm.contains("withContext(")
        )
        assertTrue(
            "ChatViewModel 必须提供 pruneExpiredSessionsAsync 供界面协程在后台线程剪枝存盘",
            vm.contains("suspend fun pruneExpiredSessionsAsync(")
        )

        val chatApp = cleanCode("src/main/java/com/example/myapplication/presentation/ui/chat/ChatApp.kt")
        assertTrue(
            "ChatApp 必须调用 viewModel.pruneExpiredSessionsAsync()",
            chatApp.contains("pruneExpiredSessionsAsync()")
        )

        val chat = cleanCode("src/main/java/com/example/myapplication/presentation/ui/chat/ChatScreen.kt")
        assertEquals(
            "ChatScreen 已由 ChatApp 包裹 WearMaterialTheme，不得嵌套第二层 WearMaterialTheme",
            0,
            Regex("""WearMaterialTheme\s*\{""").findAll(chat).count()
        )
        assertFalse(
            "流式跟焦速度 speed 不得在 snapshotFlow 每次触发时重置为 0f",
            Regex("""snapshotFlow\s*\{\s*distance\(\)\s*to\s*settled\.value[\s\S]{0,400}var\s+speed\s*=\s*0f""")
                .containsMatchIn(chat)
        )
    }

    @Test
    fun circleFitCentralizesCrownWeightAndAvoidsPairAllocationInDrawPhase() {
        val silky = cleanCode("src/main/java/com/example/myapplication/presentation/ui/scroll/SilkyScroll.kt")
        assertTrue(
            "SilkyScroll 必须提供 LocalCrownWeight 在列表级单次驱动表冠权重",
            silky.contains("LocalCrownWeight")
        )
        val circleFitIdx = silky.indexOf("fun CircleFit(")
        val circleFitEnd = silky.indexOf("fun crownFlareScaleX(")
        assertTrue(circleFitIdx in 0 until circleFitEnd)
        val circleFitBody = silky.substring(circleFitIdx, circleFitEnd)
        assertFalse(
            "CircleFit 绘制阶段不得调用返回 Pair 的 rowScaleFor 逐帧拆箱分配",
            circleFitBody.contains("val (rowScaleXAxis, rowScaleYAxis) = rowScaleFor(")
        )
        assertTrue(
            "CircleFit 必须用 mutableFloatStateOf 存储 top/bottom 避免 Float 装箱",
            circleFitBody.contains("mutableFloatStateOf(")
        )
    }

    @Test
    fun settingsContainerTransformReadsProgressInDrawPhaseAndGuardsFrameZeroFlash() {
        val container = cleanCode("src/main/java/com/example/myapplication/presentation/ui/settings/SettingsContainerTransform.kt")
        assertFalse(
            "SettingsRouteHost 不得在组合期把 progress.value 作为 Float 参数传给 SinglePillMorphOverlay",
            container.contains("progress = progress.value,")
        )
        assertTrue(
            "SinglePillMorphOverlay 必须以 lambda (() -> Float) 接收进度并在绘制/图层期求值",
            container.contains("progressProvider: () -> Float")
        )
        assertTrue(
            "SettingsRouteHost 必须同步判定待启动的同形接管首帧以防止 Frame-0 闪现内容",
            container.contains("pendingMorph")
        )
    }

    @Test
    fun chatViewModelDispatchesSaveAndPruneOntoInjectedIoDispatcher() {
        val dispatchCount = AtomicInteger(0)
        val saveLatch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "phase4-io-worker")
        }
        val delegate = executor.asCoroutineDispatcher()
        val trackingDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                dispatchCount.incrementAndGet()
                delegate.dispatch(context) {
                    try {
                        block.run()
                    } finally {
                        saveLatch.countDown()
                    }
                }
            }
        }
        try {
            val dir = Files.createTempDirectory("phase4-io").toFile()
            val fileSave = File(dir, "sessions-save.txt")
            val nowMs = 1_700_000_000_000L
            runBlocking {
                val vmSave = ChatViewModel(
                    application = Application(),
                    gateway = FakeAgentGateway().apply { preferences.sessionRetentionDays = 7 },
                    sessionStore = SessionStore(fileSave),
                    scope = CoroutineScope(Dispatchers.Default),
                    ioDispatcher = trackingDispatcher,
                    approvalWaitTimeoutMs = 0L,
                )
                vmSave.createNewSession()
                assertTrue(
                    "persistSessions 必须在超时内通过 ioDispatcher 完成落盘",
                    saveLatch.await(5, TimeUnit.SECONDS),
                )
                assertTrue("persistSessions 必须走 ioDispatcher", dispatchCount.get() >= 1)
                vmSave.stopAgent()
            }

            // 独立文件验证 pruneExpiredSessionsAsync：彻底隔离 persistSessions 后台竞态
            val filePrune = File(dir, "sessions-prune.txt")
            val storePrune = SessionStore(filePrune)
            storePrune.save(
                listOf(
                    ChatSession(id = "old2", title = "old2", createdAt = 1L),
                    ChatSession(id = "active", title = "cur", createdAt = nowMs),
                ),
                activeSessionId = "active",
            )
            val gatewayPrune = FakeAgentGateway().apply { preferences.sessionRetentionDays = 0 }
            runBlocking {
                val vmPrune = ChatViewModel(
                    application = Application(),
                    gateway = gatewayPrune,
                    sessionStore = storePrune,
                    scope = CoroutineScope(Dispatchers.Default),
                    ioDispatcher = trackingDispatcher,
                    approvalWaitTimeoutMs = 0L,
                )
                val beforeZeroPrune = dispatchCount.get()
                vmPrune.pruneExpiredSessionsAsync(nowMs = nowMs)
                assertEquals("retentionDays=0 时不触发磁盘写入", beforeZeroPrune, dispatchCount.get())

                gatewayPrune.preferences.sessionRetentionDays = 7
                val beforePrune = dispatchCount.get()
                vmPrune.pruneExpiredSessionsAsync(nowMs = nowMs)
                assertTrue("异步剪枝必须通过 ioDispatcher 写盘", dispatchCount.get() >= beforePrune + 1)
                assertFalse(
                    "过期会话必须从状态列表移除",
                    vmPrune.uiState.value.sessions.any { it.id == "old2" },
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun sessionDrawerCachesMorphShapeAndSpringsBackCancelledLeftSwipe() {
        val drawer = cleanCode("src/main/java/com/example/myapplication/presentation/ui/SessionDrawer.kt")
        assertFalse(
            "SessionDrawer 不得在 graphicsLayer 内每帧构造 RoundedCornerShape",
            Regex("""graphicsLayer\s*\{[\s\S]{0,400}shape\s*=\s*RoundedCornerShape\(""").containsMatchIn(drawer)
        )
        assertTrue(
            "SessionDrawer 必须复用 remember { Path() } 并通过 rewind + clipPath 裁剪圆角",
            drawer.contains("morphClipPath.rewind()") && drawer.contains("clipPath(")
        )
        val leftBackBody = drawer
            .substringAfter("private fun Modifier.drawerLeftBack(")
            .substringBefore("\n@Composable")
        assertTrue(
            "drawerLeftBack 取消/未达阈值松手时必须平滑动画回弹到 0f，而非直接硬切 progress.floatValue = 0f",
            leftBackBody.contains("animate(") || leftBackBody.contains("animateTo(")
        )
    }

    private fun cleanCode(path: String): String =
        readProjectFile(path)
            .replace(Regex("""/\*[\s\S]*?\*/"""), " ")
            .replace(Regex("""//[^\n]*"""), " ")
}
