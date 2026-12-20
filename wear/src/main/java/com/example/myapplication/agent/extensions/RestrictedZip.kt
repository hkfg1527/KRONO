package com.example.myapplication.agent.extensions

import java.io.File
import java.io.RandomAccessFile

/** Strict ZIP32 envelope: the archive controls bytes, never the type of extracted filesystem node. */
internal object RestrictedZip {
    data class Entry(val name: String, val size: Long, val compressed: Long, val crc: Long,
        val offset: Long, val flags: Int, val method: Int)

    fun list(file: File): List<Entry> = RandomAccessFile(file, "r").use { zip ->
        val size = zip.length()
        need(size in 22..MaxArchive)
        // Build pins are conventional ZIPs; no ZIP64, multi-volume archives, or ZIP comments.
        val endOffset = size - 22
        zip.seek(endOffset)
        need(zip.u32() == 0x06054b50L && zip.u16() == 0 && zip.u16() == 0)
        val entriesOnDisk = zip.u16()
        val count = zip.u16()
        val directorySize = zip.u32()
        val directoryOffset = zip.u32()
        need(zip.u16() == 0 && count in 2..MaxEntries && count == entriesOnDisk &&
            directoryOffset + directorySize == endOffset)
        zip.seek(directoryOffset)
        val entries = ArrayList<Entry>(count)
        val names = HashSet<String>()
        repeat(count) {
            need(zip.filePointer + 46 <= endOffset && zip.u32() == 0x02014b50L)
            zip.u16() // creator version, attributes below are always checked
            need(zip.u16() in 10..20)
            val flags = zip.u16()
            val method = zip.u16()
            need(flags and 0x0808.inv() == 0 && (method == 0 || method == 8))
            zip.skipBytes(4) // date/time
            val crc = zip.u32()
            val compressed = zip.u32()
            val uncompressed = zip.u32()
            val nameSize = zip.u16()
            val extraSize = zip.u16()
            val commentSize = zip.u16()
            need(zip.u16() == 0)
            zip.u16() // internal attributes
            val external = zip.u32()
            val offset = zip.u32()
            need(nameSize in 1..181 && extraSize <= 128 && commentSize == 0 && zip.filePointer + nameSize + extraSize <= endOffset)
            val name = zip.path(nameSize)
            val dir = name.endsWith('/')
            need(names.add(name.removeSuffix("/").lowercase(java.util.Locale.ROOT)))
            val modeType = (external ushr 28).toInt() // S_IFMT of upper-word unix mode
            need(modeType == 0 || modeType == if (dir) 4 else 8)
            need((external and 0x10L == 0L || dir) && (!dir || uncompressed == 0L))
            if (method == 0) need(compressed == uncompressed)
            zip.extras(extraSize)
            entries.add(Entry(name, uncompressed, compressed, crc, offset, flags, method))
        }
        need(zip.filePointer == endOffset)
        val physical = entries.sortedBy { it.offset }
        var priorEnd = 0L
        for ((i, entry) in physical.withIndex()) {
            val next = physical.getOrNull(i + 1)?.offset ?: directoryOffset
            need(entry.offset == priorEnd && entry.offset + 30 <= next)
            zip.seek(entry.offset)
            need(zip.u32() == 0x04034b50L && zip.u16() in 10..20 &&
                zip.u16() == entry.flags && zip.u16() == entry.method)
            zip.skipBytes(4)
            val crc = zip.u32(); val compressed = zip.u32(); val declaredSize = zip.u32()
            val name = zip.u16(); val extras = zip.u16()
            need(name == entry.name.length && extras <= 128 && zip.filePointer + name + extras <= next)
            need(zip.path(name) == entry.name)
            zip.extras(extras)
            val end = zip.filePointer + entry.compressed
            if (entry.flags and 8 == 0) {
                need(end == next && crc == entry.crc && compressed == entry.compressed && declaredSize == entry.size)
            } else {
                need(crc == 0L && compressed == 0L && declaredSize == 0L && (next - end == 12L || next - end == 16L))
                zip.seek(end)
                if (next - end == 16L) need(zip.u32() == 0x08074b50L)
                need(zip.u32() == entry.crc && zip.u32() == entry.compressed && zip.u32() == entry.size)
            }
            priorEnd = next
        }
        entries
    }

    private fun RandomAccessFile.u16(): Int = readUnsignedByte() or (readUnsignedByte() shl 8)
    private fun RandomAccessFile.u32(): Long = u16().toLong() or (u16().toLong() shl 16)
    private fun RandomAccessFile.path(size: Int): String {
        val raw = ByteArray(size)
        readFully(raw)
        need(raw.all { it in 0..127 })
        val name = raw.toString(Charsets.US_ASCII)
        need(validPath(name.removeSuffix("/")))
        return name
    }

    private fun RandomAccessFile.extras(size: Int) {
        val limit = filePointer + size
        while (filePointer < limit) {
            need(filePointer + 4 <= limit)
            val type = u16()
            val bytes = u16()
            // Metadata only; reject Unix entries with link targets, ZIP64, and alternate filenames.
            need(type in setOf(0x5455, 0x7875, 0x000a) && filePointer + bytes <= limit)
            seek(filePointer + bytes)
        }
    }
}
