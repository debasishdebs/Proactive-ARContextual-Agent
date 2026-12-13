package com.rokid.context.ai.detect

/**
 * The number-plate rule (v1.3.1; Python spike detect_objects.py): "verified" only when a text read INSIDE one vehicle's box contains the registered plate exactly after normalization, with at most [MAX_EXTRA_CHARS]
 * stray characters around it, OCR confidence at least [MIN_CONFIDENCE], and the vehicle class matching the registered class. Anything else is unverified, however much the vehicle looks like the owner's.
 */
object PlateMatch {
    const val MIN_CONFIDENCE = 0.70f
    const val MAX_EXTRA_CHARS = 2

    /** Uppercase, letters and digits only ("23 BH-4235 a" is "23BH4235A"). */
    fun normalize(text: String): String = text.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    /** Owner ruling 13 Dec: a read one or two characters off the registered plate is "probably yours", never "verified". */
    const val MAX_PROBABLE_DISTANCE = 2

    enum class Verdict { VERIFIED, PROBABLE, UNVERIFIED }

    /**
     * VERIFIED = [matches]. PROBABLE = confidence at least [MIN_CONFIDENCE], at most [MAX_EXTRA_CHARS] stray characters, and some stretch of the read is within [MAX_PROBABLE_DISTANCE] edits of the registration
     * (a misread last character: `23BH42352` for `23BH4235A`). Otherwise UNVERIFIED. The class check ([sameKind]) and "read inside ONE vehicle's box" stay the caller's job.
     */
    fun verdict(read: String, confidence: Float, registration: String): Verdict {
        if (matches(read, confidence, registration)) return Verdict.VERIFIED
        val reg = normalize(registration); val t = normalize(read)
        if (reg.isEmpty() || confidence < MIN_CONFIDENCE || t.length - reg.length > MAX_EXTRA_CHARS) return Verdict.UNVERIFIED
        return if (probable(reg, t)) Verdict.PROBABLE else Verdict.UNVERIFIED
    }

    /** Some stretch of [t] is within [MAX_PROBABLE_DISTANCE] edits of [reg] AND at most [MAX_EXTRA_CHARS] characters lie outside that stretch (both limits at once: "XX23B4235XX" is not a plate read of 23BH4235A). */
    private fun probable(reg: String, t: String): Boolean {
        for (i in 0..t.length) for (j in i..t.length) {
            if (i + (t.length - j) > MAX_EXTRA_CHARS) continue
            if (editDistance(reg, t.substring(i, j)) <= MAX_PROBABLE_DISTANCE) return true
        }
        return false
    }

    internal fun editDistance(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1, prev[j] + 1, cur[j - 1] + 1)
            prev = cur
        }
        return prev[b.length]
    }

    fun matches(read: String, confidence: Float, registration: String): Boolean {
        val reg = normalize(registration); val t = normalize(read)
        return reg.isNotEmpty() && confidence >= MIN_CONFIDENCE && t.contains(reg) && t.length - reg.length <= MAX_EXTRA_CHARS
    }

    /** COCO class names that count as the same kind: a registered "motorcycle" covers scooters and bikes. */
    fun sameKind(detected: String, registered: String): Boolean = detected == registered
}
