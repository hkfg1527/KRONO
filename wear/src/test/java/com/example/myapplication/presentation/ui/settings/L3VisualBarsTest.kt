package com.example.myapplication.presentation.ui.settings

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L3VisualBarsTest {

    @Test
    fun computeSegmentFractionsHandlesEmptyAndZeroTotals() {
        assertEquals(emptyList<Float>(), computeSegmentFractions(emptyList()))
        assertEquals(listOf(0f, 0f, 0f), computeSegmentFractions(listOf(0, 0, 0)))
        assertEquals(listOf(0f, 0f), computeSegmentFractions(listOf(-4, 0)))
    }

    @Test
    fun computeSegmentFractionsHandlesSingleAndBalancedBuckets() {
        assertEquals(listOf(1f), computeSegmentFractions(listOf(5)))
        assertEquals(listOf(0f, 1f, 0f), computeSegmentFractions(listOf(0, 7, 0)))

        val equal = computeSegmentFractions(listOf(10, 10))
        assertEquals(0.5f, equal[0], 1e-4f)
        assertEquals(0.5f, equal[1], 1e-4f)
        assertEquals(1f, equal.sum(), 1e-4f)

        val multi = computeSegmentFractions(listOf(2, 3, 5))
        assertEquals(0.2f, multi[0], 1e-4f)
        assertEquals(0.3f, multi[1], 1e-4f)
        assertEquals(0.5f, multi[2], 1e-4f)
        assertEquals(1f, multi.sum(), 1e-4f)
    }

    @Test
    fun computeSegmentFractionsKeepsTinyNonzeroSliceVisibleWithoutOverflow() {
        val skewed = computeSegmentFractions(listOf(1, 999))
        assertTrue("Tiny nonzero slice should remain visible: $skewed", skewed[0] >= 0.059f)
        assertTrue("Dominant slice should stay strictly larger: $skewed", skewed[1] > skewed[0])
        assertEquals(1f, skewed.sum(), 1e-4f)

        val negativeMixed = computeSegmentFractions(listOf(-5, 0, 1, 999))
        assertEquals(0f, negativeMixed[0], 1e-6f)
        assertEquals(0f, negativeMixed[1], 1e-6f)
        assertTrue(negativeMixed[2] >= 0.059f)
        assertEquals(1f, negativeMixed.sum(), 1e-4f)

        val manyTiny = computeSegmentFractions(List(20) { 1 })
        assertEquals(20, manyTiny.size)
        assertTrue(manyTiny.all { it > 0f })
        assertEquals(1f, manyTiny.sum(), 1e-4f)
    }

    @Test
    fun computeQuotaFractionClampsZeroNegativeAndOverflow() {
        assertEquals(0f, computeQuotaFraction(0L, 0L), 1e-6f)
        assertEquals(0f, computeQuotaFraction(10L, 0L), 1e-6f)
        assertEquals(0f, computeQuotaFraction(10L, -5L), 1e-6f)
        assertEquals(0f, computeQuotaFraction(-3L, 10L), 1e-6f)
        assertEquals(0f, computeQuotaFraction(0L, 100L), 1e-6f)
        assertEquals(0.25f, computeQuotaFraction(25L, 100L), 1e-4f)
        assertEquals(1f, computeQuotaFraction(100L, 100L), 1e-6f)
        assertEquals(1f, computeQuotaFraction(250L, 100L), 1e-6f)
    }

    @Test
    fun allExpectedM3VectorIconsExistAndAreValidMonochrome24dpVectors() {
        val required = listOf(
            "ic_m3_code_24.xml",
            "ic_m3_terminal_24.xml",
            "ic_m3_compare_24.xml",
            "ic_m3_download_24.xml",
            "ic_m3_archive_24.xml",
            "ic_m3_export_24.xml",
            "ic_m3_shield_24.xml",
            "ic_m3_policy_block_24.xml",
            "ic_m3_lock_24.xml",
            "ic_m3_verified_24.xml",
            "ic_m3_warning_24.xml",
            "ic_m3_history_24.xml",
            "ic_m3_alarm_24.xml",
            "ic_m3_pause_24.xml",
            "ic_m3_play_24.xml",
            "ic_m3_stop_24.xml",
            "ic_m3_repeat_24.xml",
            "ic_m3_sort_24.xml",
            "ic_m3_filter_24.xml",
            "ic_m3_refresh_24.xml",
            "ic_m3_memory_24.xml",
            "ic_m3_storage_24.xml",
            "ic_m3_battery_24.xml",
            "ic_m3_content_copy_24.xml",
            "ic_m3_info_24.xml",
            "ic_m3_network_24.xml",
            "ic_m3_visibility_24.xml",
            "ic_m3_thermostat_24.xml",
        )
        val drawableDir = listOf(
            File("src/main/res/drawable"),
            File("wear/src/main/res/drawable"),
        ).firstOrNull { it.isDirectory }
        requireNotNull(drawableDir) { "Cannot locate wear/src/main/res/drawable" }

        val parserFactory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val androidNs = "http://schemas.android.com/apk/res/android"
        for (name in required) {
            val file = File(drawableDir, name)
            assertTrue("Missing icon drawable: ${file.path}", file.isFile)
            val doc = parserFactory.newDocumentBuilder().parse(file)
            val root = doc.documentElement
            assertEquals("$name root element", "vector", root.tagName)
            assertEquals("$name width", "24dp", root.getAttributeNS(androidNs, "width"))
            assertEquals("$name height", "24dp", root.getAttributeNS(androidNs, "height"))
            assertEquals("$name viewportWidth", "24", root.getAttributeNS(androidNs, "viewportWidth"))
            assertEquals("$name viewportHeight", "24", root.getAttributeNS(androidNs, "viewportHeight"))

            val paths = root.getElementsByTagName("path")
            assertTrue("$name must contain at least one <path>", paths.length > 0)
            for (i in 0 until paths.length) {
                val pathEl = paths.item(i) as org.w3c.dom.Element
                assertEquals("$name fillColor", "#FFFFFFFF", pathEl.getAttributeNS(androidNs, "fillColor"))
                val data = pathEl.getAttributeNS(androidNs, "pathData")
                assertTrue("$name pathData must start with M/m", data.startsWith("M") || data.startsWith("m"))
                assertTrue("$name pathData must not be empty", data.length > 10)
            }
        }
    }
}
