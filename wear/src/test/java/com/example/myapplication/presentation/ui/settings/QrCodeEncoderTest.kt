package com.example.myapplication.presentation.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrCodeEncoderTest {

    @Test
    fun emptyOrTooLongInputReturnsNull() {
        assertNull(QrCodeEncoder.encode(""))
        assertNull(QrCodeEncoder.encode("x".repeat(120)))
    }

    @Test
    fun consoleUrlEncodesIntoValidVersion3MatrixWithFinderAndTimingPatterns() {
        val url = "http://192.168.110.139:8080/?t=8774"
        val matrix = QrCodeEncoder.encode(url)
        assertNotNull(matrix)
        matrix!!
        assertEquals("35 字节 UTF-8 应落入 Version 3-M (29x29)", 29, matrix.size)

        // 三个定位角（7x7 Finder Pattern）中心 3x3 必须为深色、外圈边框为深色
        val corners = listOf(0 to 0, 0 to (matrix.size - 7), (matrix.size - 7) to 0)
        for ((top, left) in corners) {
            for (i in 0..6) {
                assertTrue(matrix.isDark(top, left + i))
                assertTrue(matrix.isDark(top + 6, left + i))
                assertTrue(matrix.isDark(top + i, left))
                assertTrue(matrix.isDark(top + i, left + 6))
            }
            assertFalse(matrix.isDark(top + 1, left + 1))
            assertTrue(matrix.isDark(top + 3, left + 3))
        }

        // 时钟线（第 6 行与第 6 列交替）
        for (i in 8 until matrix.size - 8) {
            assertEquals(i % 2 == 0, matrix.isDark(6, i))
            assertEquals(i % 2 == 0, matrix.isDark(i, 6))
        }

        // ISO/IEC 18004 固定暗模块 (size - 8, 8)
        assertTrue(matrix.isDark(matrix.size - 8, 8))
    }

    @Test
    fun encodingScalesAcrossVersionsAndIsDeterministic() {
        val v1 = QrCodeEncoder.encode("hello")!!
        val v2 = QrCodeEncoder.encode("http://10.0.0.1:8080/?t=1")!!
        val v4 = QrCodeEncoder.encode("a".repeat(50))!!
        val v6 = QrCodeEncoder.encode("a".repeat(95))!!

        assertEquals(21, v1.size)
        assertEquals(25, v2.size)
        assertEquals(33, v4.size)
        assertEquals(41, v6.size)

        val again = QrCodeEncoder.encode("hello")!!
        for (r in 0 until v1.size) {
            for (c in 0 until v1.size) {
                assertEquals(v1.isDark(r, c), again.isDark(r, c))
            }
        }
    }
}
