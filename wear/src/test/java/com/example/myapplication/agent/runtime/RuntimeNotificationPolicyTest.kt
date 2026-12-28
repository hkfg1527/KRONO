package com.example.myapplication.agent.runtime

import org.junit.Assert.*
import org.junit.Test

class RuntimeNotificationPolicyTest {
    @Test fun activeTasksKeepTheForegroundHostWhenOnlyTaskCountsAreDisabled() {
        val plan = runtimeNotificationPlan(
            consoleRequested = false,
            optedIn = false,
            canNotify = true,
            running = 1,
            waiting = 0,
        )

        assertTrue("活跃任务仍需前台宿主以保持继续运行契约", plan.keepHost)
        assertFalse("关闭开关只隐藏任务数量，不应显示计数", plan.showTaskCounts)
    }

    @Test fun lastTaskCannotStopAnExplicitConsoleAndTaskHostingNeverEnablesOne() {
        for (console in listOf(false, true)) {
            for (optedIn in listOf(false, true)) {
                for (granted in listOf(false, true)) {
                    for ((running, approval) in listOf(0 to 0, 1 to 0, 0 to 1, 2 to 1)) {
                        val plan = runtimeNotificationPlan(console, optedIn, granted, running, approval)
                        val shouldHostTasks = granted && (running + approval > 0)
                        assertEquals(console || shouldHostTasks, plan.keepHost)
                        assertEquals(optedIn && shouldHostTasks, plan.showTaskCounts)
                    }
                }
            }
        }
        val listening = runtimeNotificationPlan(true, true, true, 1, 0)
        val afterLast = runtimeNotificationPlan(true, true, true, 0, 0)
        val revoked = runtimeNotificationPlan(true, true, false, 1, 0)
        assertTrue(listening.showTaskCounts)
        assertTrue(afterLast.keepHost)
        assertTrue(revoked.keepHost)
        assertFalse(revoked.showTaskCounts)
    }
}
