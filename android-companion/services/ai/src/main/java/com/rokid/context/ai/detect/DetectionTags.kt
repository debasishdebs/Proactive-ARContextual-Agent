package com.rokid.context.ai.detect

/**
 * What a detector, the plate rule or OCR found in ONE photo, as the memory row that tags the photo's Moment (plan "Tagging design", 13 Dec 2026): a plain sentence Ask and the search indexes can use, a [tags] string of
 * `key:value` tokens separated by a SPACE (the `memory.tags` convention: whole-token search matches a token exactly), the model's [confidence], and whether it is a [highTier] fact (an OCR read, a verified plate) or a hedged one (probable, possible). Pure: no storage here; the phone worker turns a
 * [DetectionTag] into a `memory` row linked to the frame, so the FTS and embedding indexes, `model_attribution` and Forget apply to it like to any memory.
 */
/** A face box as fractions (0..1) of the photo's width and height, so it fits the original at any size. */
class NormBox(val x: Float, val y: Float, val w: Float, val h: Float) {
    /** The tag token: `box:0.1234,0.2345,0.3000,0.4000` (4 decimals; a dot decimal whatever the phone's language). */
    fun token(): String = "box:" + listOf(x, y, w, h).joinToString(",") { "%.4f".format(java.util.Locale.ROOT, it) }

    companion object {
        /** The box of [b] (pixels of an image [imgW] x [imgH]) clamped inside the photo; null when the image or the box has no size. */
        fun of(b: FaceBox, imgW: Int, imgH: Int): NormBox? {
            if (imgW <= 0 || imgH <= 0 || b.w <= 0f || b.h <= 0f) return null
            val x1 = (b.x / imgW).coerceIn(0f, 1f); val y1 = (b.y / imgH).coerceIn(0f, 1f); val x2 = ((b.x + b.w) / imgW).coerceIn(0f, 1f); val y2 = ((b.y + b.h) / imgH).coerceIn(0f, 1f)
            return if (x2 > x1 && y2 > y1) NormBox(x1, y1, x2 - x1, y2 - y1) else null
        }

        /** The box in a tags string (space separated tokens), or null when there is none or it is malformed. */
        fun parse(tags: String): NormBox? {
            val t = tags.split(' ').firstOrNull { it.startsWith("box:") } ?: return null
            val v = t.removePrefix("box:").split(',').map { it.toFloatOrNull() ?: return null }
            return if (v.size == 4 && v.all { it in 0f..1f } && v[2] > 0f && v[3] > 0f) NormBox(v[0], v[1], v[2], v[3]) else null
        }
    }
}

data class DetectionTag(val type: String, val text: String, val tags: String, val confidence: Double, val highTier: Boolean)

object DetectionTags {
    /** `MemoryEntity.type` values for tags (a person's NAME is not written here: names come only from the owner's confirmed enrolment). */
    const val OCR_TEXT = "OCR_TEXT"
    const val VEHICLE = "VEHICLE"
    const val PERSON = "PERSON"

    const val MIN_OCR_CONFIDENCE = 0.70f
    const val MAX_OCR_CHARS = 60

    /** An owned vehicle the plate rule checks against: [label] reads in the sentence ("Tata Nexon"), [registration] is the normalized plate. */
    data class Owned(val label: String, val registration: String)

    /** One OCR read becomes a tag only when it is confident and plausible text (not punctuation, not a screen of noise). A confident OCR read outranks a model description: it is stored as a high-tier fact. */
    fun ocr(text: String, confidence: Float): DetectionTag? {
        val t = text.trim().replace(Regex("\\s+"), " ")
        if (slug(t).isEmpty() || confidence < MIN_OCR_CONFIDENCE || t.length > MAX_OCR_CHARS || t.count { it.isLetterOrDigit() } < 2) return null
        return DetectionTag(OCR_TEXT, "Text in the photo: $t", "src:ocr conf:${fmt(confidence)} text:${slug(t)}", confidence.toDouble(), highTier = true)
    }

    /** A vehicle box with the plate verdict for the owner's vehicle of the same kind (null = none registered or no plate read). */
    fun vehicle(box: VehicleBox, verdict: PlateMatch.Verdict, owned: Owned?): DetectionTag {
        val common = "src:detector cls:${box.name} conf:${fmt(box.score)}"
        return when {
            verdict == PlateMatch.Verdict.VERIFIED && owned != null ->
                DetectionTag(VEHICLE, "Your ${owned.label} (${owned.registration}) is in the photo", "$common verdict:verified plate:${owned.registration.lowercase()}", box.score.toDouble(), highTier = true)
            verdict == PlateMatch.Verdict.PROBABLE && owned != null ->
                DetectionTag(VEHICLE, "Probably your ${owned.label} (${owned.registration}) is in the photo", "$common verdict:probable plate:${owned.registration.lowercase()}", box.score.toDouble(), highTier = false)
            else -> DetectionTag(VEHICLE, "A ${box.name} is in the photo", "$common verdict:unverified", box.score.toDouble(), highTier = false)
        }
    }

    /** v1.4.0: people are counted, never named (counts only until the owner enrols people). */
    fun people(count: Int): DetectionTag? =
        if (count <= 0) null else DetectionTag(PERSON, if (count == 1) "1 person is in the photo" else "$count people are in the photo", "src:face count:$count", 1.0, highTier = false)

    /**
     * v1.4.1: an ENROLLED person is named ("Asha is in the photo"; "Possibly Asha is in the photo" for a possible match); null for an unknown tier or a name that has no searchable form. The tags `person:<slug>` are what Ask
     * finds by token and what removing the person deletes by. Only [FaceMatcher] results reach here: names come from the owner's enrolment.
     */
    fun personNamed(name: String, tier: FaceThresholds.Tier, score: Float = 0f, box: NormBox? = null): DetectionTag? {
        val n = name.trim(); val s = slug(n)
        if (s.isEmpty() || tier == FaceThresholds.Tier.UNKNOWN) return null
        val confident = tier == FaceThresholds.Tier.CONFIDENT
        return DetectionTag(PERSON, if (confident) "$n is in the photo" else "Possibly $n is in the photo", "src:face person:$s tier:${if (confident) "confident" else "possible"}" + (box?.let { " " + it.token() } ?: ""), score.coerceIn(0f, 1f).toDouble(), highTier = confident)
    }

    /** The searchable form of a text read: lowercase letters and digits of any script, runs of anything else become one dash, at most 30 characters (a `text:b204` token matches the whole word "B204"). */
    internal fun slug(t: String): String = java.text.Normalizer.normalize(t, java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}\\p{M}]+"), "-").trim('-').take(30)

    /** The whole-token form a targeted search uses: tags are stored lowercase by the memory writer, so a query token must be lowercase too (`token("plate", "23BH4235A") == "plate:23bh4235a"`, `token("text", "ROLL OF HONOUR") == "text:roll-of-honour"`). */
    fun token(key: String, value: String): String = if (key == "plate") "plate:${PlateMatch.normalize(value).lowercase(java.util.Locale.ROOT)}" else "$key:${slug(value)}"   // the SAME canonicalization as the stored tokens, so a query for "ROLL OF HONOUR" is `text:roll-of-honour`

    private fun fmt(v: Float) = "%.2f".format(java.util.Locale.ROOT, v)
}
