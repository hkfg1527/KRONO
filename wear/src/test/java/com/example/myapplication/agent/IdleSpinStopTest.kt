package com.example.myapplication.agent

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空转收口轮次（设置项 idle_spin_stop_after）的语义与真实接线。
 *
 * 这个旋钮决定"同一份调用重复几次就停手"：调太激进会打断正常重试，调太宽容等于放任死循环，
 * 所以夹取必须在策略里做，而且主循环与子代理必须共用同一份判据。
 */
class IdleSpinStopTest {

    @Test
    fun theFactoryBehaviourIsUnchanged() {
        // 出厂 5：3 次提示、5 次停手
        assertEquals(IdleSpinDecision.CONTINUE, AgentLoopPolicy.idleSpinDecision(2))
        assertEquals(IdleSpinDecision.NUDGE, AgentLoopPolicy.idleSpinDecision(3))
        assertEquals(IdleSpinDecision.NUDGE, AgentLoopPolicy.idleSpinDecision(4))
        assertEquals(IdleSpinDecision.STOP, AgentLoopPolicy.idleSpinDecision(5))
        assertEquals(IdleSpinDecision.STOP, AgentLoopPolicy.idleSpinDecision(9))
    }

    @Test
    fun aCustomStopAlsoMovesTheNudge() {
        // 调到 3：第 2 次就该提示，第 3 次收口（提示永远在停手前 2 轮）
        assertEquals(IdleSpinDecision.NUDGE, AgentLoopPolicy.idleSpinDecision(2, stopAfter = 3))
        assertEquals(IdleSpinDecision.STOP, AgentLoopPolicy.idleSpinDecision(3, stopAfter = 3))
        // 调到 8：第 7 次仍是提示
        assertEquals(IdleSpinDecision.NUDGE, AgentLoopPolicy.idleSpinDecision(7, stopAfter = 8))
        assertEquals(IdleSpinDecision.STOP, AgentLoopPolicy.idleSpinDecision(8, stopAfter = 8))
    }

    @Test
    fun outOfRangeStopsAreClampedInsideThePolicy() {
        // 1（越界下界）夹到 2：第二次相同调用就停
        assertEquals(IdleSpinDecision.STOP, AgentLoopPolicy.idleSpinDecision(2, stopAfter = 1))
        // 99 夹到 8：第 7 次还只是提示
        assertEquals(IdleSpinDecision.NUDGE, AgentLoopPolicy.idleSpinDecision(7, stopAfter = 99))
    }

    @Test
    fun theAggressiveStopHasNoNudgeTurnAndThatIsTheContract() {
        // 设置项允许的最小值 = 2：第二次相同调用直接停手。提示轮 = stop − 2，在这里夹到 2，
        // 而 STOP 分支先判 —— 所以最小档下 NUDGE 不可达。这是口径（第二次就是最后一次机会），
        // 不是漏判：三条断言把这条口径钉死，改语义必须先红这里。
        assertEquals(
            "最小档下第一次重复必须仍在继续（不能拦住正常重试）",
            IdleSpinDecision.CONTINUE,
            AgentLoopPolicy.idleSpinDecision(1, stopAfter = 2),
        )
        assertEquals(
            "最小档下第二次重复直接停手，没有提示轮",
            IdleSpinDecision.STOP,
            AgentLoopPolicy.idleSpinDecision(2, stopAfter = 2),
        )
        // 3..8 档提示必须可达，且永远早于停手
        for (stop in 3..8) {
            val turn = (2 until stop).firstOrNull {
                AgentLoopPolicy.idleSpinDecision(it, stopAfter = stop) == IdleSpinDecision.NUDGE
            }
            assertTrue("stopAfter=" + stop + " 的提示轮不可达", turn != null)
            assertTrue("提示轮必须早于停手轮：stopAfter=" + stop, (turn ?: 0) < stop)
            assertEquals(
                IdleSpinDecision.STOP,
                AgentLoopPolicy.idleSpinDecision(stop, stopAfter = stop),
            )
        }
    }

    @Test
    fun theDetectorUsesTheConfiguredStop() {
        val detector = IdleSpinDetector(stopAfter = 2)
        assertEquals(IdleSpinDecision.CONTINUE, detector.observe("a#1"))
        assertEquals(IdleSpinDecision.STOP, detector.observe("a#1"))
    }

    @Test
    fun bothLoopsShareTheSamePreference() {
        val dispatcher = readProjectFile("src/main/java/com/example/myapplication/agent/AgentDispatcher.kt")
        assertTrue(
            "主循环必须读偏好",
            dispatcher.contains("IdleSpinDetector(preferences.idleSpinStopAfter)")
        )
        assertTrue(
            "子代理 runner 必须接通专属的 subagentIdleSpinLimit 阈值",
            dispatcher.contains("idleSpinStopAfter = preferences.subagentIdleSpinLimit")
        )
        val runner = readProjectFile("src/main/java/com/example/myapplication/agent/SubAgentRunner.kt")
        assertTrue(
            "子代理内部必须用夹取后的 idleSpinStopAfter 构造检测器",
            runner.contains("IdleSpinDetector(effectiveIdleSpinLimit)"),
        )
    }

    @Test
    fun thePreferenceIsClampedToTwoThroughEight() {
        val p = AgentPreferences(FakeSharedPreferences())
        assertEquals(AgentLoopPolicy.IDLE_SPIN_STOP_AFTER, p.idleSpinStopAfter)
        p.idleSpinStopAfter = 0
        assertEquals(AgentLoopPolicy.MIN_IDLE_SPIN_STOP, p.idleSpinStopAfter)
        p.idleSpinStopAfter = 50
        assertEquals(AgentLoopPolicy.MAX_IDLE_SPIN_STOP, p.idleSpinStopAfter)
    }
}
