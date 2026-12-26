package com.example.myapplication.presentation.ui

import com.example.myapplication.readProjectFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 第三级模型详情页的成功回执必须保持 M3E 信息胶囊层级。 */
class M3EDetailPagesVisualTest {

    @Test
    fun modelFetchSuccessUsesTheSharedInfoRowInBothDetailFlows() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt",
        )
        val detailFlows = source.substringBefore("private fun M3EModelFetchSuccessSummary")
        assertEquals(
            "模型中心与拉取模型动作页应共用同一个成功回执组件",
            2,
            Regex("M3EModelFetchSuccessSummary\\(").findAll(detailFlows).count(),
        )
        val helper = source.substringAfter("private fun M3EModelFetchSuccessSummary")
        assertTrue("成功回执必须使用设置详情页的信息胶囊", helper.contains("SettingsInfoRow("))
        assertTrue("成功回执标题必须本地化", helper.contains("R.string.settings_row_fetch_models"))
    }

    @Test
    fun detailHeaderUsesLowEmphasisSurfaceAndPreservesTouchTarget() {
        val source = readProjectFile(
            "src/main/java/com/example/myapplication/presentation/ui/settings/M3EDetailPages.kt",
        )
        val header = source.substringAfter("private fun M3EDetailHeader")
            .substringBefore("@Composable", missingDelimiterValue = source)
        assertTrue("三级详情标题应使用低强调表面，避免每页形成高对比硬分割", header.contains("surfaceContainerLow"))
        assertTrue("三级详情标题应保留至少 56dp 的可触区域",
            header.contains("heightIn(min = SettingsLayout.RowMinHeight)") || header.contains("heightIn(min = 56.dp)"))
        assertEquals(56f, com.example.myapplication.presentation.ui.settings.SettingsLayout.RowMinHeight.value, 0f)
        assertTrue("三级详情标题应提供稳定的 UI 测试标记", header.contains("M3E_DETAIL_HEADER_TAG"))
        assertTrue("详情标题不应复用主操作的 primaryContainer", !header.contains("primaryContainer"))
    }
}
