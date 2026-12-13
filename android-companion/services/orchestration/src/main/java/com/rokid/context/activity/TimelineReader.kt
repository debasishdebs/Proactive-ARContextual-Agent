package com.rokid.context.activity

import java.io.File
import java.io.FileInputStream

/**
 * Reads the day files [TimelineStore] wrote, for the export (design 2026-12-08 section 4.2). Read-only. Offsets are BYTE offsets in an append-only file, so the same
 * `after` always gives the same lines; a last line without `\n` (torn or still being written) is never returned; a line that is not one of our records is skipped and
 * counted as bad. [beforeRead] is called first (the store writes its buffer, so today is complete).
 */
class TimelineReader(private val dir: () -> File, private val beforeRead: () -> Unit = {}) {
    class Raw(val offset: Long, val endOffset: Long, val kind: String, val line: String)

    /**
     * [next] = the byte offset to continue from (equals `after` when nothing was read); [eof] = the reader reached the end of the complete lines OF THE SNAPSHOT. [badEnds] = the end offset of every skipped bad line, so a caller that
     * returns less than the whole chunk counts only the bad lines up to its own cursor. [length] = the readable file length snapshotted at open: every row, count and the eof of this chunk is relative to it.
     */
    class Chunk(val lines: List<Raw>, val next: Long, val eof: Boolean, val badEnds: List<Long>, val length: Long) { val bad: Int get() = badEnds.size }

    /** An `after` offset that is not the start of a complete line of the day file (inside a line, or past the end): the route answers 400. */
    class BadOffsetException(message: String) : IllegalArgumentException(message)

    class DayInfo(val day: String, val bytes: Long, val lines: Int, val bad: Int, val firstTs: Long?, val lastTs: Long?, val kinds: Map<String, Int>, val withFeat: Int)

    /** Test seam: runs right after the snapshot of the file length (a writer appending now must not change this read). */
    @Volatile internal var afterSnapshot: () -> Unit = {}

    fun file(day: String): File? = if (DAY.matches(day)) File(dir(), "$day.ndjson").takeIf { it.isFile } else null

    fun dayNames(): List<String> = (dir().listFiles() ?: emptyArray()).filter { it.isFile && TimelineStore.DAY_FILE.matches(it.name) }.map { it.name.substringBefore('.') }.sorted()

    /** Counts per day by a streaming scan of the line prefixes (no JSON parse). */
    fun days(): List<DayInfo> {
        beforeRead()
        return dayNames().mapNotNull { d -> file(d)?.let { f -> scan(d, f) } }
    }

    private fun scan(day: String, f: File): DayInfo {
        val len = f.length() // snapshot: an append during the scan belongs to the next read
        var lines = 0; var bad = 0; var first: Long? = null; var last: Long? = null; var feat = 0
        val kinds = LinkedHashMap<String, Int>()
        forEachLine(f, 0L, len) { _, _, text ->
            lines++
            val k = kindOf(text)
            if (k == null) bad++ else {
                kinds.merge(k, 1, Int::plus)
                val ts = tsOf(text)
                if (ts != null) { if (first == null) first = ts; last = ts }
                if (k == "frame" && text.contains("\"feat\":")) feat++
            }
            true
        }
        return DayInfo(day, len, lines, bad, first, last, kinds, feat)
    }

    /**
     * At most [maxLines] lines of [kinds] (record kinds) from byte offset [after]; null = no such day. The file length is read ONCE at open and bounds everything (rows, counts, eof): an append
     * during the request cannot change this page's boundary. [after] must be 0 or the offset right after a `\n` and not past the snapshot, else [BadOffsetException].
     */
    fun read(day: String, after: Long, maxLines: Int, kinds: Set<String>): Chunk? {
        beforeRead()
        val f = file(day) ?: return null
        if (after < 0) throw BadOffsetException("negative offset")
        val len = f.length()
        afterSnapshot()
        if (after > len) throw BadOffsetException("offset past the end")
        if (after > 0 && !endsLine(f, after)) throw BadOffsetException("offset inside a line")
        val out = ArrayList<Raw>(); val badEnds = ArrayList<Long>()
        var pos = after; var stoppedEarly = false
        forEachLine(f, after, len) { off, endOff, text ->
            val k = kindOf(text)
            if (k == null) { badEnds.add(endOff); pos = endOff; true }
            else if (k !in kinds) { pos = endOff; true }
            else if (out.size >= maxLines) { stoppedEarly = true; false }
            else { out.add(Raw(off, endOff, k, text)); pos = endOff; true }
        }
        return Chunk(out, pos, !stoppedEarly, badEnds, len)
    }

    private fun endsLine(f: File, at: Long): Boolean = java.io.RandomAccessFile(f, "r").use { it.seek(at - 1); it.read() == '\n'.code }

    companion object {
        private val DAY = Regex("^\\d{4}-\\d{2}-\\d{2}$")
        private const val PREFIX = "{\"v\":1,\"t\":\""
        val ALL_KINDS = setOf("meta", "ctx", "frame", "hint", "sess")

        /** The record kind of a stored line, or null when the line is not one of ours (torn, foreign, other schema version). */
        fun kindOf(text: String): String? {
            if (!text.startsWith(PREFIX) || !text.endsWith("}")) return null
            val e = text.indexOf('"', PREFIX.length)
            if (e < 0) return null
            return text.substring(PREFIX.length, e).takeIf { it in ALL_KINDS }
        }

        fun tsOf(text: String): Long? {
            val i = text.indexOf("\"ts\":"); if (i < 0) return null
            var j = i + 5; val s = j
            while (j < text.length && text[j].isDigit()) j++
            return text.substring(s, j).toLongOrNull()
        }

        /**
         * Calls [each] with (start offset, end offset after the newline, text) for every COMPLETE line from [from] up to the snapshot length [until] (bytes after it are never read); stop when it returns false.
         * A trailing part without `\n` is not a line. Returns the offset after the last complete line seen.
         */
        private fun forEachLine(f: File, from: Long, until: Long, each: (Long, Long, String) -> Boolean): Long {
            var offset = from
            FileInputStream(f).use { ins ->
                if (from > 0 && ins.skip(from) < from) return offset
                val buf = ByteArray(64 * 1024)
                val line = java.io.ByteArrayOutputStream(512)
                var lineStart = from; var pos = from
                while (pos < until) {
                    val n = ins.read(buf, 0, minOf(buf.size.toLong(), until - pos).toInt()); if (n < 0) break
                    var s = 0
                    for (i in 0 until n) {
                        if (buf[i] == '\n'.code.toByte()) {
                            line.write(buf, s, i - s)
                            val endOff = pos + i + 1
                            val text = line.toString(Charsets.UTF_8.name()); line.reset()
                            if (!each(lineStart, endOff, text)) return lineStart
                            lineStart = endOff; offset = endOff; s = i + 1
                        }
                    }
                    line.write(buf, s, n - s); pos += n
                }
            }
            return offset
        }
    }
}
