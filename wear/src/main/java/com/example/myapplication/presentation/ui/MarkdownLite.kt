package com.example.myapplication.presentation.ui

/**
 * 极简 Markdown 清洗：
 * 只剥离成对出现的强调标记与反引号，未配对的标记（数学乘号、snake_case、流式半截标记）原样保留。
 * 实现刻意避开"一整条正则删掉所有星号"的做法：先扫描标记游程，再只删除成对的那几个字符。
 */

private val MARKER_CHARS = listOf('*', '_', '`')

/** 整行就是代码围栏（含可选语言标识）时，该行不是正文。 */
private val fenceLineRegex = Regex("^```[A-Za-z0-9_+#.-]*$")

/** 列表符号前缀（- * + 与 1. 这类），必须原样保留，且不参与强调配对。 */
private val listMarkerRegex = Regex("^[ \t]{0,4}([-*+]|[0-9]{1,3}\\.)[ \t]")

/**
 * 清洗一行内的成对强调标记，不会删除任何未配对的标记字符。
 *
 * @param hideUnclosedTail 流式渲染时置 true：末行尚未闭合的标记暂时隐藏，
 *        保证逐字增长时可见文本单调增长（先出现 `**`，再出现正文，而不是闪一下标记）。
 */
fun stripEmphasisMarkers(raw: String, hideUnclosedTail: Boolean = false): String {
    if (raw.isEmpty()) return raw
    val lines = raw.split('\n')
    val lastIndex = lines.lastIndex
    return lines.mapIndexed { index, line ->
        stripLine(line, streaming = hideUnclosedTail && index == lastIndex)
    }.joinToString("\n")
}

/** 一个连续标记游程，例如 `**` 是长度 2 的星号游程。 */
private class MarkerRun(
    val start: Int,
    val length: Int,
    val char: Char,
    val opens: Boolean,
    val closes: Boolean
)

private fun stripLine(line: String, streaming: Boolean): String {
    if (line.isEmpty()) return line
    if (fenceLineRegex.matches(line.trim())) return ""
    // 整行只有标记字符（流式半截标记）时整行先隐藏
    if (streaming && line.none { it.isContentChar() }) return ""

    val prefix = listMarkerRegex.find(line)?.value ?: ""
    return prefix + stripPairedRuns(line.substring(prefix.length), streaming)
}

private fun Char.isContentChar(): Boolean =
    this != '*' && this != '_' && this != '`' && !isWhitespace()

private fun stripPairedRuns(text: String, streaming: Boolean): String {
    val runs = findMarkerRuns(text)
    if (runs.isEmpty()) return text
    val paired = BooleanArray(runs.size)

    // 同字符、同长度的游程按出现顺序两两配对：**a** 与 *b* 互不干扰
    for (marker in MARKER_CHARS) {
        val sameChar = runs.indices.filter { runs[it].char == marker }
        for (group in sameChar.groupBy { runs[it].length }.values) {
            var k = 0
            while (k + 1 < group.size) {
                val open = group[k]
                val close = group[k + 1]
                if (runs[open].opens && runs[close].closes) {
                    paired[open] = true
                    paired[close] = true
                    k += 2
                } else {
                    k += 1
                }
            }
        }
    }

    val builder = StringBuilder(text.length)
    var cursor = 0
    for ((index, run) in runs.withIndex()) {
        val drop = paired[index] || (streaming && !paired[index] && run.isUnclosedMarker())
        if (drop) {
            builder.append(text, cursor, run.start)
            cursor = run.start + run.length
        }
    }
    if (cursor == 0) return text
    builder.append(text, cursor, text.length)
    return builder.toString()
}

/** 未闭合标记：长度 >= 2 的双标记，或"后面还接着正文"的开启标记。 */
private fun MarkerRun.isUnclosedMarker(): Boolean = length >= 2 || opens

private fun findMarkerRuns(text: String): List<MarkerRun> {
    val runs = mutableListOf<MarkerRun>()
    var i = 0
    while (i < text.length) {
        val char = text[i]
        if (char != '*' && char != '_' && char != '`') {
            i++
            continue
        }
        var end = i
        while (end < text.length && text[end] == char) end++
        val prev = text.getOrNull(i - 1)
        val next = text.getOrNull(end)
        if (isMarkerRun(prev, next, char)) {
            runs.add(
                MarkerRun(
                    start = i,
                    length = end - i,
                    char = char,
                    opens = next != null && !next.isWhitespace(),
                    closes = prev != null && !prev.isWhitespace()
                )
            )
        }
        i = end
    }
    return runs
}

/** 判断一个标记游程是否可能承担强调作用，否则它只是正文里的普通字符。 */
private fun isMarkerRun(prev: Char?, next: Char?, char: Char): Boolean {
    // 2*3、2*3*4 这类乘号
    if (prev != null && next != null && prev.isDigit() && next.isDigit()) return false
    // my_config_file 这类词内下划线
    if (char == '_' && prev.isAsciiAlnum() && next.isAsciiAlnum()) return false
    return true
}

private fun Char?.isAsciiAlnum(): Boolean =
    this != null && (this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9')
/**
 * 流式增量清洗器：把 [stripEmphasisMarkers] 的全量重算降成「只处理新增部分」。
 *
 * 为什么需要：流式每 32ms 更新一次，若每次都把整段文本 split + 逐行 regex + 标记配对，
 * 2000 字回复的总开销是 O(n²)，真表上表现为周期性 48~117ms 的长帧。
 *
 * 实现：以最后一个换行为界，前半部分（已完成的完整行）只在**新增了完整行**时增量追加；
 * 末行因为 hideUnclosedTail 只影响它，每次都重新算（单行成本可忽略）。
 * 输入不是上一次的前缀扩展时自动回退到全量重算，保证正确性优先。
 */
class StreamingMarkdownStripper {
    private var lastRaw: String = ""
    private var cachedHeadEnd: Int = 0
    private val cachedHeadStripped = StringBuilder()
    private val tail = TailLineState()

    fun strip(raw: String, hideUnclosedTail: Boolean): String {
        if (raw.isEmpty()) {
            reset()
            return raw
        }
        val isExtension = raw.length >= lastRaw.length &&
            raw.regionMatches(0, lastRaw, 0, lastRaw.length)
        if (!isExtension) {
            reset()
        }
        lastRaw = raw

        // 逐行将已结束的完整行提交进 cachedHeadStripped，避免重复 split/substring/regex。
        while (true) {
            val nl = raw.indexOf('\n', cachedHeadEnd)
            if (nl < 0) break
            tail.consume(raw, lineStart = cachedHeadEnd, lineEnd = nl, lineClosed = true)
            tail.appendNonStreaming(raw, lineEnd = nl, out = cachedHeadStripped)
            cachedHeadStripped.append('\n')
            cachedHeadEnd = nl + 1
            tail.reset()
        }

        tail.consume(raw, lineStart = cachedHeadEnd, lineEnd = raw.length, lineClosed = false)
        val tailLen = raw.length - cachedHeadEnd
        if (cachedHeadEnd == 0) {
            return if (hideUnclosedTail) tail.renderStreaming(raw, tailLen, raw.length)
            else tail.renderNonStreaming(raw, raw.length)
        }
        val out = StringBuilder(cachedHeadStripped.length + tailLen)
        out.append(cachedHeadStripped)
        if (hideUnclosedTail) {
            tail.appendStreaming(raw, tailLen, raw.length, out)
        } else {
            tail.appendNonStreaming(raw, raw.length, out)
        }
        return out.toString()
    }

    private fun reset() {
        lastRaw = ""
        cachedHeadEnd = 0
        cachedHeadStripped.setLength(0)
        tail.reset()
    }

    private class RunRecord(
        val start: Int,
        val length: Int,
        val char: Char,
        val opens: Boolean,
        val closes: Boolean,
        var paired: Boolean = false,
    )

    /** 单行增量扫描状态：只处理新追加字符，未闭合尾部最多保留一个待定标记游程。 */
    private class TailLineState {
        private var lineStart: Int = 0
        private var scanMetaIndex: Int = 0
        private var hasContent: Boolean = false
        private var fenceState: Int = FENCE_LEADING_WS
        private var prefixDecided: Boolean = false
        private var prefixLen: Int = 0
        private var bodyCursor: Int = 0
        private val finalizedRuns = ArrayList<RunRecord>()
        private val pendingOpen = HashMap<Long, Int>()
        private val committedStreaming = StringBuilder()

        private val bodyStart: Int get() = lineStart + prefixLen

        fun reset() {
            lineStart = 0
            scanMetaIndex = 0
            hasContent = false
            fenceState = FENCE_LEADING_WS
            prefixDecided = false
            prefixLen = 0
            bodyCursor = 0
            finalizedRuns.clear()
            pendingOpen.clear()
            committedStreaming.setLength(0)
        }

        fun consume(raw: String, lineStart: Int, lineEnd: Int, lineClosed: Boolean) {
            if (this.lineStart != lineStart) {
                reset()
                this.lineStart = lineStart
                this.scanMetaIndex = lineStart
            }
            while (scanMetaIndex < lineEnd) {
                val ch = raw[scanMetaIndex++]
                if (!hasContent && ch.isContentChar()) hasContent = true
                fenceState = nextFenceState(fenceState, ch)
            }
            val lineLen = lineEnd - lineStart
            if (!prefixDecided && (lineClosed || lineLen >= MAX_LIST_PREFIX_LEN)) {
                val probeEnd = minOf(lineEnd, lineStart + MAX_LIST_PREFIX_LEN)
                prefixLen = listMarkerRegex.find(raw.substring(lineStart, probeEnd))?.value?.length ?: 0
                prefixDecided = true
                bodyCursor = lineStart + prefixLen
            }
            if (!prefixDecided) return

            var i = bodyCursor
            while (i < lineEnd) {
                val ch = raw[i]
                if (ch != '*' && ch != '_' && ch != '`') {
                    committedStreaming.append(ch)
                    i++
                    continue
                }
                var end = i
                while (end < lineEnd && raw[end] == ch) end++
                if (end == lineEnd && !lineClosed) {
                    // 末尾游程尚未见到后继字符，其 opens/isMarkerRun 仍可能随续写变化，留待下次确认。
                    break
                }
                val prev = if (i > bodyStart) raw[i - 1] else null
                val next = if (end < lineEnd) raw[end] else null
                if (isMarkerRun(prev, next, ch)) {
                    val length = end - i
                    val opens = next != null && !next.isWhitespace()
                    val closes = prev != null && !prev.isWhitespace()
                    val runIdx = finalizedRuns.size
                    val record = RunRecord(i - bodyStart, length, ch, opens, closes)
                    finalizedRuns.add(record)
                    val key = pairKey(ch, length)
                    val openIdx = pendingOpen[key]
                    if (openIdx != null) {
                        if (closes) {
                            finalizedRuns[openIdx].paired = true
                            record.paired = true
                            pendingOpen.remove(key)
                        } else if (opens) {
                            pendingOpen[key] = runIdx
                        } else {
                            pendingOpen.remove(key)
                        }
                    } else if (opens) {
                        pendingOpen[key] = runIdx
                    }
                    if (!record.paired && length < 2 && !opens) {
                        committedStreaming.append(raw, i, end)
                    }
                } else {
                    committedStreaming.append(raw, i, end)
                }
                i = end
            }
            bodyCursor = i
        }

        fun renderStreaming(raw: String, lineLen: Int, lineEnd: Int): String {
            if (lineLen == 0) return ""
            if (!prefixDecided) return stripLine(raw.substring(lineStart, lineEnd), streaming = true)
            if (isCurrentlyFence(fenceState) || !hasContent) return ""
            val trailingSingleChar = trailingUnpairedSingleChar(raw, lineEnd)
            if (prefixLen == 0 && trailingSingleChar == null) return committedStreaming.toString()
            val out = StringBuilder(prefixLen + committedStreaming.length + 1)
            appendStreaming(raw, lineLen, lineEnd, out)
            return out.toString()
        }

        fun appendStreaming(raw: String, lineLen: Int, lineEnd: Int, out: StringBuilder) {
            if (lineLen == 0) return
            if (!prefixDecided) {
                out.append(stripLine(raw.substring(lineStart, lineEnd), streaming = true))
                return
            }
            if (isCurrentlyFence(fenceState) || !hasContent) return
            out.append(raw, lineStart, bodyStart)
            out.append(committedStreaming)
            trailingUnpairedSingleChar(raw, lineEnd)?.let(out::append)
        }

        fun renderNonStreaming(raw: String, lineEnd: Int): String {
            if (lineEnd == lineStart) return ""
            if (!prefixDecided) return stripLine(raw.substring(lineStart, lineEnd), streaming = false)
            if (isCurrentlyFence(fenceState)) return ""
            val out = StringBuilder(lineEnd - lineStart)
            appendNonStreaming(raw, lineEnd, out)
            return out.toString()
        }

        fun appendNonStreaming(raw: String, lineEnd: Int, out: StringBuilder) {
            if (lineEnd == lineStart) return
            if (!prefixDecided) {
                out.append(stripLine(raw.substring(lineStart, lineEnd), streaming = false))
                return
            }
            if (isCurrentlyFence(fenceState)) return
            out.append(raw, lineStart, bodyStart)
            val trailingOpenIdx = trailingPairedOpenIndex(raw, lineEnd)
            val hasTrailingRun = bodyCursor < lineEnd
            if (finalizedRuns.isEmpty() && !hasTrailingRun) {
                out.append(raw, bodyStart, lineEnd)
                return
            }
            var cursor = bodyStart
            for (index in finalizedRuns.indices) {
                val run = finalizedRuns[index]
                if (!run.paired && index != trailingOpenIdx) continue
                val runStart = bodyStart + run.start
                out.append(raw, cursor, runStart)
                cursor = runStart + run.length
            }
            val bodyEnd = if (trailingOpenIdx != null) bodyCursor else lineEnd
            out.append(raw, cursor, bodyEnd)
        }

        private fun trailingPairedOpenIndex(raw: String, lineEnd: Int): Int? {
            if (bodyCursor >= lineEnd) return null
            val prev = if (bodyCursor > bodyStart) raw[bodyCursor - 1] else null
            val ch = raw[bodyCursor]
            if (!isMarkerRun(prev, null, ch)) return null
            val closes = prev != null && !prev.isWhitespace()
            if (!closes) return null
            val length = lineEnd - bodyCursor
            return pendingOpen[pairKey(ch, length)]
        }

        private fun trailingUnpairedSingleChar(raw: String, lineEnd: Int): Char? {
            if (bodyCursor >= lineEnd) return null
            val length = lineEnd - bodyCursor
            if (length != 1) return null
            return if (trailingPairedOpenIndex(raw, lineEnd) == null) raw[bodyCursor] else null
        }

        private companion object {
            const val MAX_LIST_PREFIX_LEN = 9
            const val FENCE_LEADING_WS = 0
            const val FENCE_TICKS_1 = 1
            const val FENCE_TICKS_2 = 2
            const val FENCE_TICKS_3 = 3
            const val FENCE_BODY = 4
            const val FENCE_TRAILING_WS = 5
            const val FENCE_NO = 6

            fun pairKey(char: Char, length: Int): Long =
                (char.code.toLong() shl 32) or (length.toLong() and 0xFFFFFFFFL)

            fun isCurrentlyFence(state: Int): Boolean =
                state == FENCE_TICKS_3 || state == FENCE_BODY || state == FENCE_TRAILING_WS

            fun isFenceInfoChar(ch: Char): Boolean =
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                    ch == '_' || ch == '+' || ch == '#' || ch == '.' || ch == '-'

            fun nextFenceState(state: Int, ch: Char): Int = when (state) {
                FENCE_LEADING_WS -> when {
                    ch <= ' ' -> FENCE_LEADING_WS
                    ch == '`' -> FENCE_TICKS_1
                    else -> FENCE_NO
                }
                FENCE_TICKS_1 -> if (ch == '`') FENCE_TICKS_2 else FENCE_NO
                FENCE_TICKS_2 -> if (ch == '`') FENCE_TICKS_3 else FENCE_NO
                FENCE_TICKS_3, FENCE_BODY -> when {
                    isFenceInfoChar(ch) -> FENCE_BODY
                    ch <= ' ' -> FENCE_TRAILING_WS
                    else -> FENCE_NO
                }
                FENCE_TRAILING_WS -> if (ch <= ' ') FENCE_TRAILING_WS else FENCE_NO
                else -> FENCE_NO
            }
        }
    }
}
