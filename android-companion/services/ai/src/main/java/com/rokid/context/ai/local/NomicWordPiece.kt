package com.rokid.context.ai.local

import java.io.File
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale

/**
 * BERT WordPiece tokenizer matching HF `tokenizers` 0.22.2 on nomic-ai/nomic-embed-text-v1.5 (`tokenizer.json`, vocab.txt of 30,522 lines).
 * Exact ids are pinned by the golden test. Steps (see DESIGN-D7C section 3.1):
 *  1. malformed UTF-16 (lone surrogates) -> U+FFFD; 2. the five added specials are cut out of the RAW text (case-sensitive, anywhere);
 *  3. per remaining segment: clean_text (drop U+0000, U+FFFD, Cc/Cf/Co except tab/LF/CR; Unicode White_Space -> ' '), CJK spacing,
 *     NFD + drop Mn, lowercase PER CODE POINT; 4. split on whitespace, each punctuation code point is its own word;
 *  5. WordPiece (max 100 code points per word, else [UNK]); 6. [CLS] + at most 510 ids + [SEP].
 * Pure and thread-safe after construction.
 */
class NomicWordPiece(private val vocab: Map<String, Int>) {
    private val unk = vocab[UNK] ?: error("vocab has no $UNK")
    val clsId: Int = vocab[CLS] ?: error("vocab has no $CLS")
    val sepId: Int = vocab[SEP] ?: error("vocab has no $SEP")
    private val specials: Map<String, Int> = SPECIALS.associateWith { vocab[it] ?: error("vocab has no $it") }

    /** Token ids including [CLS] and [SEP], at most [MAX_LEN] long. */
    fun encode(text: String): LongArray {
        val body = ArrayList<Int>()
        for (seg in splitSpecials(sanitize(text))) {
            if (body.size >= MAX_LEN - 2) break
            if (seg.special != null) body += seg.special else wordPieces(seg.text, body, MAX_LEN - 2)
        }
        val n = minOf(body.size, MAX_LEN - 2)
        val out = LongArray(n + 2)
        out[0] = clsId.toLong()
        for (i in 0 until n) out[i + 1] = body[i].toLong()
        out[n + 1] = sepId.toLong()
        return out
    }

    private class Seg(val text: String, val special: Int?)

    private fun splitSpecials(s: String): List<Seg> {
        val out = ArrayList<Seg>()
        var last = 0
        var i = 0
        while (i < s.length) {
            if (s[i] == '[') {
                val hit = SPECIALS.firstOrNull { s.startsWith(it, i) }
                if (hit != null) {
                    if (i > last) out += Seg(s.substring(last, i), null)
                    out += Seg(hit, specials.getValue(hit))
                    i += hit.length; last = i
                    continue
                }
            }
            i++
        }
        if (last < s.length) out += Seg(s.substring(last), null)
        return out
    }

    private fun wordPieces(segment: String, out: MutableList<Int>, limit: Int) {
        for (word in preTokenize(normalize(segment))) {
            if (out.size >= limit) return
            pieces(word, out)
        }
    }

    private fun pieces(word: String, out: MutableList<Int>) {
        val cps = word.codePointCount(0, word.length)
        if (cps > MAX_WORD_CODE_POINTS) { out += unk; return }
        val found = ArrayList<Int>()
        var start = 0
        while (start < word.length) {
            var end = word.length
            var id = -1
            while (end > start) {
                val sub = if (start == 0) word.substring(0, end) else "##" + word.substring(start, end)
                val v = vocab[sub]
                if (v != null) { id = v; break }
                end = word.offsetByCodePoints(end, -1)
            }
            if (id < 0) { out += unk; return }
            found += id
            start = end
        }
        out += found
    }

    companion object {
        const val MAX_LEN = 512
        const val MAX_WORD_CODE_POINTS = 100
        private const val UNK = "[UNK]"
        private const val CLS = "[CLS]"
        private const val SEP = "[SEP]"
        private val SPECIALS = listOf("[PAD]", UNK, CLS, SEP, "[MASK]")

        fun load(input: InputStream): NomicWordPiece {
            val map = HashMap<String, Int>(40_000)
            input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                var i = 0
                for (line in lines) map[line.trimEnd('\r', '\n')] = i++
            }
            return NomicWordPiece(map)
        }

        fun load(file: File): NomicWordPiece = file.inputStream().use { load(it) }

        /** Unpaired surrogates -> U+FFFD (clean_text then removes them). */
        internal fun sanitize(s: String): String {
            var bad = false
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { i += 2; continue }
                if (Character.isSurrogate(c)) { bad = true; break }
                i++
            }
            if (!bad) return s
            val sb = StringBuilder(s.length)
            i = 0
            while (i < s.length) {
                val c = s[i]
                if (Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { sb.append(c).append(s[i + 1]); i += 2; continue }
                sb.append(if (Character.isSurrogate(c)) '�' else c)
                i++
            }
            return sb.toString()
        }

        internal fun normalize(s: String): String {
            val cleaned = StringBuilder(s.length + 8)
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                if (cp == 0 || cp == 0xFFFD || isControl(cp)) continue
                val c = if (isWhitespace(cp)) ' '.code else cp
                if (isCjk(c)) cleaned.append(' ').appendCodePoint(c).append(' ') else cleaned.appendCodePoint(c)
            }
            val nfd = Normalizer.normalize(cleaned, Normalizer.Form.NFD)
            val out = StringBuilder(nfd.length)
            i = 0
            while (i < nfd.length) {
                val cp = nfd.codePointAt(i)
                i += Character.charCount(cp)
                if (Character.getType(cp) == Character.NON_SPACING_MARK.toInt()) continue
                out.append(String(Character.toChars(cp)).lowercase(Locale.ROOT))
            }
            return out.toString()
        }

        internal fun preTokenize(s: String): List<String> {
            val words = ArrayList<String>()
            val cur = StringBuilder()
            var i = 0
            fun flush() { if (cur.isNotEmpty()) { words += cur.toString(); cur.setLength(0) } }
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                when {
                    isWhitespace(cp) -> flush()
                    isPunctuation(cp) -> { flush(); words += String(Character.toChars(cp)) }
                    else -> cur.appendCodePoint(cp)
                }
            }
            flush()
            return words
        }

        /** Cc, Cf, Co (NOT Cn, NOT Cs) except tab, LF, CR. Unassigned scalars are kept and later become [UNK]. */
        private fun isControl(cp: Int): Boolean {
            if (cp == 9 || cp == 10 || cp == 13) return false
            val t = Character.getType(cp)
            return t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt() || t == Character.PRIVATE_USE.toInt()
        }

        /** Unicode White_Space property (Rust `char::is_whitespace`). */
        private fun isWhitespace(cp: Int): Boolean = when (cp) {
            in 0x09..0x0D, 0x20, 0x85, 0xA0, 0x1680, in 0x2000..0x200A, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
            else -> false
        }

        private fun isCjk(cp: Int): Boolean =
            cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF || cp in 0x20000..0x2A6DF || cp in 0x2A700..0x2B73F ||
                cp in 0x2B740..0x2B81F || cp in 0x2B920..0x2CEAF || cp in 0xF900..0xFAFF || cp in 0x2F800..0x2FA1F

        private fun isPunctuation(cp: Int): Boolean {
            if (cp in 33..47 || cp in 58..64 || cp in 91..96 || cp in 123..126) return true
            return when (Character.getType(cp)) {
                Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(), Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(), Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt() -> true
                else -> false
            }
        }
    }
}
