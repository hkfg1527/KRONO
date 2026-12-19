package com.example.myapplication.presentation.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 诊断摘要（[SettingsKey.DIAG_EXPORT]）的纯函数规格。
 *
 * 这份文本是**要交出去的**：只写能自证的事实（版本 / 机型 / SDK / 内存 / 模型），
 * 不写密钥、不写地址、不写会话内容。日志段只保留最后 20 条，多给的输入截尾、
 * 一条都没有时写占位 —— 空标题会被读成"日志丢失"。
 */
class DiagnosticReportTest {

    private fun facts(logs: List<String> = emptyList()) = DiagnosticFacts(
        versionName = "0.0.0.321",
        versionCode = 359,
        deviceModel = "Google Pixel Watch 2",
        sdkInt = 33,
        heapMaxMb = 384L,
        heapUsedMb = 174L,
        modelName = "deepseek-chat",
        recentLogLines = logs,
    )

    private fun logLinesOf(report: String): List<String> = report.lines().filter { it.startsWith("- ") }

    @Test
    fun everyFactLandsOnItsOwnLine() {
        val report = buildDiagnosticReport(facts())
        assertTrue("摘要标题应使用新品牌名 KRONO", report.startsWith("KRONO diagnostic summary"))
        assertTrue("版本行要同时带 versionName 与 versionCode", report.contains("version: 0.0.0.321 (359)"))
        assertTrue(report.contains("device: Google Pixel Watch 2"))
        assertTrue(report.contains("sdk: 33"))
        assertTrue("内存写的是堆上限与堆已用（384 / 174）", report.contains("memory: heap max 384 MB / used 174 MB"))
        assertTrue(report.contains("model: deepseek-chat"))
    }

    @Test
    fun onlyTheLastTwentyLogLinesAreKept() {
        val report = buildDiagnosticReport(facts((1..25).map { "line-" + it }))
        val lines = logLinesOf(report)
        assertEquals("最多 20 条", DIAG_LOG_TAIL_LIMIT, lines.size)
        assertTrue("留下的是最新的那 20 条（line-6..line-25）", lines.first().endsWith("line-6"))
        assertEquals("- line-25", lines.last())
        assertFalse("更早的行必须被截掉，否则摘要会无限长", report.contains("line-5"))
    }

    @Test
    fun emptyLogsAndBlankModelDegradeToPlaceholders() {
        val report = buildDiagnosticReport(facts().copy(modelName = "   "))
        assertTrue("空模型名不能留一个空行", report.contains("model: (unset)"))
        assertTrue("没有日志时必须写明占位原因", report.contains("[placeholder]"))
        assertEquals("占位只占一行", 1, logLinesOf(report).size)
    }
}
