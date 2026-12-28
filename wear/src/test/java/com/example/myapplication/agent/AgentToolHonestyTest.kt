package com.example.myapplication.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.test.core.app.ApplicationProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 工具"诚实性"测试：**必须调用真实工具入口**，而不是在测试里自己把结论抄一遍。
 *
 * 这里原来三条是自证式的（自己 `new Date()` 再断言格式、自己写一个常量再断言它等于自己、
 * 断言数据类存了构造参数）—— 一条都没碰被测代码，永远绿。0.0.0.90 / 0.0.0.100 审查两次点名。
 * 现在改成走 [AgentToolRegistry.executeTool]。
 *
 * 必须跑 Robolectric：工具层用 `org.json` 解析参数，纯 JVM 下它是桩
 * （`isReturnDefaultValues = true`），`optString` 返回 null 会直接把工具打成 NPE ——
 * 那测的就不是诚实性，而是"桩坏没坏"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AgentToolHonestyTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()

    private fun registry(): AgentToolRegistry =
        AgentToolRegistry(context, AgentPreferences(FakeSharedPreferences()))

    @Test
    fun getDeviceStatusNeverFabricatesCpuLoadOrOptimalHealth() = runBlocking {
        val result = registry().executeTool(
            ToolCall(id = "c1", name = "get_device_status", arguments = "{}")
        )
        val output = result.output
        assertFalse("不许再硬编码 CPU 负载：" + output, output.contains("cpu_load_percent"))
        assertFalse("不许再硬编码 optimal 状态：" + output, output.contains("\"optimal\""))
    }

    @Test
    fun vibrateDeviceDoesNotClaimRequestedFeedbackWasVerified() = runBlocking {
        val result = registry().executeTool(
            ToolCall(id = "c1v", name = "vibrate_device", arguments = "{\"pattern\":\"short\"}")
        )
        val output = result.output
        assertTrue(
            "触觉调用必须如实报告请求、不可用或触发错误：" + output,
            output.contains("\"status\":\"requested\"") ||
                output.contains("\"status\":\"unavailable\"") ||
                output.contains("\"status\":\"error\"")
        )
        assertFalse("系统返回请求已提交不等于振感已核验：" + output, output.contains("\"outcome_verified\":true"))
        assertFalse("不得伪报触觉已核验：" + output, output.contains("\"verified\":true"))
    }

    @Test
    fun webSearchRejectsBlankQueriesThroughTheRealGate() = runBlocking {
        val registry = registry()
        for (blank in listOf("", "   ", "\t\n")) {
            val result = registry.executeTool(
                ToolCall(id = "c2", name = "web_search", arguments = "{\"query\":\"" + blank + "\"}")
            )
            assertTrue(
                "空关键词必须被真实入口挡下（query=[" + blank + "]）：" + result.output,
                result.output.contains("搜索关键词不可为空") || result.isError
            )
        }
        // 反方向：非空关键词不该走到"关键词不可为空"
        val ok = registry.executeTool(
            ToolCall(id = "c3", name = "web_search", arguments = "{\"query\":\"Android Wear OS\"}")
        )
        assertFalse("非空关键词不该被当成空：" + ok.output, ok.output.contains("搜索关键词不可为空"))
    }

    @Test
    fun unknownToolAndErrorJsonMarkResultAsIsErrorTrue() = runBlocking {
        val registry = registry()
        val unknown = registry.executeTool(ToolCall(id = "c4", name = "totally_unknown_tool", arguments = "{}"))
        assertTrue("未知工具回执必须标 isError=true", unknown.isError)

        val emptySearch = registry.executeTool(ToolCall(id = "c5", name = "web_search", arguments = "{\"query\":\"\"}"))
        assertTrue("返回 status=error 的回执必须标 isError=true", emptySearch.isError)
    }
}
