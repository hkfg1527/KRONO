package com.example.myapplication.presentation.ui.settings

import java.nio.charset.StandardCharsets

/**
 * 轻量纯 Kotlin 二维码矩阵（无第三方依赖）。
 * 遵循 ISO/IEC 18004：Byte 模式（UTF-8）、纠错等级 M、Version 1..6（最多 106 字节）。
 */
data class QrMatrix(val size: Int, private val modules: BooleanArray) {
    /** 第 [row] 行第 [col] 列是否为深色模块。 */
    fun isDark(row: Int, col: Int): Boolean = modules[row * size + col]
}

object QrCodeEncoder {

    private data class VersionSpec(
        val version: Int,
        val dataBytes: Int,
        val ecPerBlock: Int,
        val blockCount: Int,
        val alignmentCenters: IntArray,
    ) {
        val size: Int get() = 17 + 4 * version
        val maxPayloadBytes: Int get() = dataBytes - 2
        val blockDataBytes: Int get() = dataBytes / blockCount
    }

    // ISO/IEC 18004 Version 1..6, Error Correction Level M
    private val Versions = arrayOf(
        VersionSpec(version = 1, dataBytes = 16, ecPerBlock = 10, blockCount = 1, alignmentCenters = intArrayOf()),
        VersionSpec(version = 2, dataBytes = 28, ecPerBlock = 16, blockCount = 1, alignmentCenters = intArrayOf(6, 18)),
        VersionSpec(version = 3, dataBytes = 44, ecPerBlock = 26, blockCount = 1, alignmentCenters = intArrayOf(6, 22)),
        VersionSpec(version = 4, dataBytes = 64, ecPerBlock = 18, blockCount = 2, alignmentCenters = intArrayOf(6, 26)),
        VersionSpec(version = 5, dataBytes = 86, ecPerBlock = 24, blockCount = 2, alignmentCenters = intArrayOf(6, 30)),
        VersionSpec(version = 6, dataBytes = 108, ecPerBlock = 16, blockCount = 4, alignmentCenters = intArrayOf(6, 34)),
    )

    private const val FormatMask = 0x5412
    private const val FormatBchPoly = 0x537
    private const val EcLevelMBits = 0 // ISO/IEC 18004: L=01, M=00, Q=11, H=10

    // GF(256) 对数/指数表（本原多项式 x^8 + x^4 + x^3 + x^2 + 1 = 0x11D）
    private val GfExp = IntArray(512)
    private val GfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GfExp[i] = x
            GfLog[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) {
            GfExp[i] = GfExp[i - 255]
        }
    }

    /** 将文本编码为二维码矩阵；超长或为空时返回 null。 */
    fun encode(text: String): QrMatrix? {
        if (text.isEmpty()) return null
        val payload = text.toByteArray(StandardCharsets.UTF_8)
        val spec = Versions.firstOrNull { payload.size <= it.maxPayloadBytes } ?: return null
        val dataCodewords = buildDataCodewords(payload, spec)
        val finalStream = interleaveWithEc(dataCodewords, spec)
        return buildBestMatrix(spec, finalStream)
    }

    private fun buildDataCodewords(payload: ByteArray, spec: VersionSpec): IntArray {
        val bits = ArrayList<Int>(spec.dataBytes * 8)
        fun appendBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        // Byte mode indicator (0100) + 8-bit length (Version 1..9)
        appendBits(0b0100, 4)
        appendBits(payload.size, 8)
        for (b in payload) appendBits(b.toInt() and 0xFF, 8)
        val capacityBits = spec.dataBytes * 8
        val terminatorLen = minOf(4, capacityBits - bits.size)
        appendBits(0, terminatorLen)
        while (bits.size % 8 != 0) bits.add(0)

        val out = IntArray(spec.dataBytes)
        var idx = 0
        while (idx * 8 < bits.size) {
            var byte = 0
            for (j in 0 until 8) byte = (byte shl 1) or bits[idx * 8 + j]
            out[idx++] = byte
        }
        val pad = intArrayOf(0xEC, 0x11)
        var p = 0
        while (idx < spec.dataBytes) {
            out[idx++] = pad[p++ and 1]
        }
        return out
    }

    private fun interleaveWithEc(data: IntArray, spec: VersionSpec): IntArray {
        val blockLen = spec.blockDataBytes
        val dataBlocks = Array(spec.blockCount) { b ->
            data.copyOfRange(b * blockLen, (b + 1) * blockLen)
        }
        val ecBlocks = Array(spec.blockCount) { b ->
            reedSolomonEc(dataBlocks[b], spec.ecPerBlock)
        }
        val total = spec.dataBytes + spec.blockCount * spec.ecPerBlock
        val result = IntArray(total)
        var pos = 0
        for (i in 0 until blockLen) {
            for (b in 0 until spec.blockCount) result[pos++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecPerBlock) {
            for (b in 0 until spec.blockCount) result[pos++] = ecBlocks[b][i]
        }
        return result
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else GfExp[GfLog[a] + GfLog[b]]

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val root = GfExp[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    private fun reedSolomonEc(data: IntArray, ecCount: Int): IntArray {
        val gen = rsGeneratorPoly(ecCount)
        val remainder = IntArray(ecCount)
        for (d in data) {
            val factor = d xor remainder[0]
            System.arraycopy(remainder, 1, remainder, 0, ecCount - 1)
            remainder[ecCount - 1] = 0
            if (factor != 0) {
                for (i in 0 until ecCount) {
                    remainder[i] = remainder[i] xor gfMul(gen[i + 1], factor)
                }
            }
        }
        return remainder
    }

    private fun buildBestMatrix(spec: VersionSpec, codewords: IntArray): QrMatrix {
        val size = spec.size
        val base = BooleanArray(size * size)
        val reserved = BooleanArray(size * size)

        fun setModule(r: Int, c: Int, dark: Boolean, isFunc: Boolean = true) {
            if (r !in 0 until size || c !in 0 until size) return
            val i = r * size + c
            base[i] = dark
            if (isFunc) reserved[i] = true
        }

        // Finder patterns + separators
        fun placeFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val r = top + dr
                    val c = left + dc
                    if (r !in 0 until size || c !in 0 until size) continue
                    val inBox = dr in 0..6 && dc in 0..6
                    val dark = inBox && (
                        dr == 0 || dr == 6 || dc == 0 || dc == 6 ||
                            (dr in 2..4 && dc in 2..4)
                        )
                    setModule(r, c, dark)
                }
            }
        }
        placeFinder(0, 0)
        placeFinder(0, size - 7)
        placeFinder(size - 7, 0)

        // Timing patterns
        for (i in 8 until size - 8) {
            val dark = (i % 2 == 0)
            setModule(6, i, dark)
            setModule(i, 6, dark)
        }

        // Alignment patterns (skip corners occupied by finder patterns)
        val centers = spec.alignmentCenters
        for (cr in centers) {
            for (cc in centers) {
                val hitsFinder =
                    (cr <= 8 && cc <= 8) ||
                        (cr <= 8 && cc >= size - 9) ||
                        (cr >= size - 9 && cc <= 8)
                if (hitsFinder) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val dark = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1
                        setModule(cr + dr, cc + dc, dark)
                    }
                }
            }
        }

        // Reserve format info slots + dark module
        for (i in 0..8) {
            if (i != 6) {
                reserved[8 * size + i] = true
                reserved[i * size + 8] = true
            }
        }
        for (i in 0 until 8) {
            reserved[8 * size + (size - 1 - i)] = true
            if (i < 7) reserved[(size - 1 - i) * size + 8] = true
        }
        setModule(size - 8, 8, true)

        // Zigzag data placement
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var col = size - 1
        var upward = true
        while (col > 0) {
            if (col == 6) col--
            val rows = if (upward) (size - 1 downTo 0) else (0 until size)
            for (r in rows) {
                for (dx in 0..1) {
                    val c = col - dx
                    val i = r * size + c
                    if (reserved[i]) continue
                    val dark = if (bitIdx < totalBits) {
                        val cw = codewords[bitIdx ushr 3]
                        ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                    } else {
                        false
                    }
                    base[i] = dark
                    bitIdx++
                }
            }
            col -= 2
            upward = !upward
        }

        // Evaluate all 8 standard mask patterns and pick lowest penalty
        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestModules = BooleanArray(0)
        for (mask in 0..7) {
            val candidate = base.copyOf()
            for (r in 0 until size) {
                for (c in 0 until size) {
                    val i = r * size + c
                    if (!reserved[i] && maskBit(mask, r, c)) {
                        candidate[i] = !candidate[i]
                    }
                }
            }
            applyFormatInfo(candidate, size, mask)
            val penalty = computePenalty(candidate, size)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
                bestModules = candidate
            }
        }
        @Suppress("UNUSED_VARIABLE")
        val chosen = bestMask
        return QrMatrix(size, bestModules)
    }

    private fun maskBit(mask: Int, r: Int, c: Int): Boolean = when (mask) {
        0 -> (r + c) % 2 == 0
        1 -> r % 2 == 0
        2 -> c % 3 == 0
        3 -> (r + c) % 3 == 0
        4 -> ((r / 2) + (c / 3)) % 2 == 0
        5 -> ((r * c) % 2 + (r * c) % 3) == 0
        6 -> (((r * c) % 2 + (r * c) % 3) % 2) == 0
        7 -> (((r + c) % 2 + (r * c) % 3) % 2) == 0
        else -> false
    }

    private fun formatBits(mask: Int): Int {
        val data = (EcLevelMBits shl 3) or mask
        var rem = data shl 10
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) {
                rem = rem xor (FormatBchPoly shl (i - 10))
            }
        }
        return ((data shl 10) or rem) xor FormatMask
    }

    private fun applyFormatInfo(modules: BooleanArray, size: Int, mask: Int) {
        val bits = formatBits(mask)
        fun bit(pos: Int): Boolean = ((bits ushr pos) and 1) != 0

        // Copy 1: top-left around finder
        for (i in 0..5) modules[8 * size + i] = bit(14 - i)
        modules[8 * size + 7] = bit(8)
        modules[8 * size + 8] = bit(7)
        modules[7 * size + 8] = bit(6)
        for (i in 0..5) modules[(5 - i) * size + 8] = bit(5 - i)

        // Copy 2: bottom-left vertical & top-right horizontal
        for (i in 0..6) modules[(size - 1 - i) * size + 8] = bit(14 - i)
        for (i in 0..7) modules[8 * size + (size - 8 + i)] = bit(7 - i)
        modules[(size - 8) * size + 8] = true
    }

    private fun computePenalty(m: BooleanArray, size: Int): Int {
        var penalty = 0
        // Rule 1: runs of 5+ identical modules in rows/cols
        for (r in 0 until size) {
            var run = 1
            var prev = m[r * size]
            for (c in 1 until size) {
                val cur = m[r * size + c]
                if (cur == prev) run++ else {
                    if (run >= 5) penalty += 3 + (run - 5)
                    run = 1
                    prev = cur
                }
            }
            if (run >= 5) penalty += 3 + (run - 5)
        }
        for (c in 0 until size) {
            var run = 1
            var prev = m[c]
            for (r in 1 until size) {
                val cur = m[r * size + c]
                if (cur == prev) run++ else {
                    if (run >= 5) penalty += 3 + (run - 5)
                    run = 1
                    prev = cur
                }
            }
            if (run >= 5) penalty += 3 + (run - 5)
        }
        // Rule 2: 2x2 blocks of identical modules
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val v = m[r * size + c]
                if (m[r * size + c + 1] == v && m[(r + 1) * size + c] == v && m[(r + 1) * size + c + 1] == v) {
                    penalty += 3
                }
            }
        }
        // Rule 4: dark ratio balance
        var darkCount = 0
        for (v in m) if (v) darkCount++
        val pct = (darkCount * 100) / (size * size)
        val fivePercentDiff = kotlin.math.abs(pct - 50) / 5
        penalty += fivePercentDiff * 10
        return penalty
    }
}
