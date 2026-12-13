package com.rokid.context.core.model.activity

/**
 * Activity training timeline, schema v1 (design 2026-12-08). One JSON object per line; the phone writes it, the dump API exports it.
 *
 * Content allow-list: numbers, booleans, enum names and fixed words, ids that already exist in Room. NEVER captions, memory text,
 * place names, coordinates, Wi-Fi/Bluetooth names or audio. Every key goes through [JsonLine.key], which checks [TimelineSchema.KEYS];
 * every string value must match [TimelineSchema.SAFE_VALUE]. A record that breaks either rule is not written ([TimelineEncoder.encode] = null).
 * A null field is simply absent from the line (absent = unknown / not available).
 */
object TimelineSchema {
    const val VERSION = 1

    /** Record kinds (`t`). */
    const val META = "meta"
    const val CTX = "ctx"
    const val FRAME = "frame"
    const val HINT = "hint"
    const val SESS = "sess"
    val KINDS = listOf(CTX, FRAME, HINT, SESS)

    /** The context sources' ids (they are keys of the `src` object). */
    val SOURCE_IDS = listOf("phone_activity", "phone_steps", "phone_speed", "phone_car", "watch_app", "image_intent", "phone_airplane")

    /** Every key a line may carry. */
    val KEYS: Set<String> = setOf(
        "v", "t", "ts", "tz",
        "app", "fusion", "glassesHash",
        "why", "st", "cand", "conf", "since", "rs", "pd", "vs", "apply", "src", "in", "ph", "gl", "aud",
        "g", "ar", "en", "stp", "spd", "car", "air", "w", "it",
        "s", "sf", "age", "a", "spm", "kmh", "pr", "n", "c", "hr", "steps", "l",
        "batt", "chg", "scr", "use", "net", "therm",
        "link", "worn", "west", "battAge", "buf", "paused", "po",
        "wid", "cap", "sid", "seq", "mo", "dw", "bl", "lu", "gb", "mk", "ctx", "feat",
        "ch", "same", "f60", "heat",
        "ev",
    ) + SOURCE_IDS

    /** Substrings no key may ever contain (no coordinates, free text, names). */
    val BANNED_KEY_PARTS = listOf("lat", "lon", "lng", "text", "name", "caption", "address", "ssid", "bssid", "mac", "audio", "transcript")

    /** String values: enum names, fixed words, ids. No spaces, no free text. */
    val SAFE_VALUE = Regex("^[A-Za-z0-9_.:+\\-]{0,64}$")

    /**
     * FIELD-SPECIFIC shapes for the opaque wire fields (P3). [SAFE_VALUE] only says "no spaces, no quotes": an SSID such as `Home_WiFi_5G` or a device name passes it. These fields have real, narrow formats,
     * so the encoder holds them to those: the glasses session id is 16 hex digits (or the fixed words `fixed`/`mark`), a classifier/fusion hash is 6-16 hex digits or `default`, a wire frame id is one lower-case letter, digits,
     * `_` and hex digits (the glasses mint `g<ms>_<6 hex>`: no name, MAC, BSSID or address shape fits).
     */
    val SID = Regex("^([0-9a-f]{16}|fixed|mark)$")
    val HASH = Regex("^([0-9a-f]{6,16}|default)$")
    val WID = Regex("^[a-z][0-9]{0,16}(_[0-9a-f]{1,16})?$") // glasses `g<ms>_<6 hex>`, Room/test `f_<hex>`; no upper case, no second word: not a name
    /** An app version: `1.9.3`, `1.9.3-s63` (two or three numeric parts, so not an IPv4 address, then a short suffix). */
    val APP = Regex("^[0-9]{1,4}(\\.[0-9]{1,4}){1,2}(\\.[A-Za-z][0-9A-Za-z]{0,15}|[_+\\-][0-9A-Za-z]{1,16}){0,3}$") // a dotted suffix must start with a letter: "192.168.1.20" is an address, not a version

    val NET = setOf("wifi", "cell", "none", "other")
    val SESS_EVENTS = setOf(
        "hub_start", "hub_stop", "link_up", "link_down", "worn", "unworn", "wear_unknown",
        "paused", "resumed", "phone_chg_on", "phone_chg_off", "user_exit",
    )
    val CTX_WHY = setOf("change", "tick", "start", "rebuild")
}

/** A record the encoder refused (bad key, bad value). Internal control flow only. */
class TimelineSchemaViolation(message: String) : RuntimeException(message)

/** Minimal allocation-light JSON object writer with the allow-list checks. */
class JsonLine(capacity: Int = 512) {
    private val sb = StringBuilder(capacity)
    private val first = BooleanArray(8) // nesting stack of "next member is the first"
    private var depth = 0

    init { sb.append('{'); first[0] = true }

    private fun sep() { if (first[depth]) first[depth] = false else sb.append(',') }

    private fun name(k: String) {
        if (k !in TimelineSchema.KEYS) throw TimelineSchemaViolation("key")
        sep(); sb.append('"').append(k).append("\":")
    }

    fun long(k: String, v: Long?): JsonLine { if (v != null) { name(k); sb.append(v) }; return this }
    fun int(k: String, v: Int?): JsonLine { if (v != null) { name(k); sb.append(v) }; return this }
    fun bool(k: String, v: Boolean?): JsonLine { if (v != null) { name(k); sb.append(v) }; return this }

    /** Three decimals at most; NaN and infinities are dropped. */
    fun num(k: String, v: Float?): JsonLine { if (v != null && v.isFinite()) { name(k); sb.append(fmt(v.toDouble())) }; return this }
    fun num(k: String, v: Double?): JsonLine { if (v != null && v.isFinite()) { name(k); sb.append(fmt(v)) }; return this }

    fun str(k: String, v: String?): JsonLine {
        if (v == null) return this
        if (!TimelineSchema.SAFE_VALUE.matches(v)) throw TimelineSchemaViolation("value")
        name(k); sb.append('"').append(v).append('"'); return this
    }

    fun strs(k: String, v: Collection<String>?): JsonLine {
        if (v == null) return this
        name(k); sb.append('[')
        var f = true
        for (s in v) {
            if (!TimelineSchema.SAFE_VALUE.matches(s)) throw TimelineSchemaViolation("value")
            if (!f) sb.append(','); f = false
            sb.append('"').append(s).append('"')
        }
        sb.append(']'); return this
    }

    fun nums(k: String, v: List<Float>?): JsonLine {
        if (v == null) return this
        name(k); sb.append('[')
        v.forEachIndexed { i, x -> if (i > 0) sb.append(','); sb.append(if (x.isFinite()) fmt(x.toDouble()) else "null") }
        sb.append(']'); return this
    }

    fun open(k: String) { name(k); sb.append('{'); depth++; if (depth >= first.size) throw TimelineSchemaViolation("depth"); first[depth] = true }
    fun close() { sb.append('}'); depth-- }

    fun build(): String { check(depth == 0); return sb.append('}').toString() }

    private fun fmt(d: Double): String {
        val r = Math.round(d * 1000.0) / 1000.0
        return if (r == Math.rint(r) && Math.abs(r) < 1e15) r.toLong().toString() else r.toString()
    }
}

/** Phone/glasses/context blocks shared by `ctx` and `frame`. */
data class PhBlock(val batt: Int?, val chg: Boolean?, val scr: Boolean?, val use: Boolean?, val net: String?, val therm: Int?) {
    fun writeFull(j: JsonLine) { j.open("ph"); j.int("batt", batt).bool("chg", chg).bool("scr", scr).bool("use", use).str("net", net).int("therm", therm); j.close() }
    /** The short form a frame carries (cached values). */
    fun writeShort(j: JsonLine) { j.open("ph"); j.bool("use", use).bool("scr", scr).bool("chg", chg).int("batt", batt).str("net", net); j.close() }
}

data class GlBlock(
    val link: Boolean?, val worn: Boolean?, val west: Boolean?, val batt: Int?, val battAge: Long?, val buf: Int?, val paused: Boolean?, val po: List<String>?,
) {
    fun writeFull(j: JsonLine) { j.open("gl"); j.bool("link", link).bool("worn", worn).bool("west", west).int("batt", batt).long("battAge", battAge).int("buf", buf).bool("paused", paused).strs("po", po); j.close() }
    fun writeShort(j: JsonLine) { j.open("gl"); j.bool("worn", worn).bool("west", west); j.close() }
    companion object { val EMPTY = GlBlock(null, null, null, null, null, null, null, null) }
}

sealed interface TimelineRecord {
    val kind: String
    fun write(j: JsonLine)
}

data class MetaRecord(val app: String, val fusion: String, val glassesHash: String?) : TimelineRecord {
    override val kind get() = TimelineSchema.META
    override fun write(j: JsonLine) { j.str("app", app.also { if (it != "unknown" && !TimelineSchema.APP.matches(it)) throw TimelineSchemaViolation("app") }).str("fusion", fusion.takeIf { TimelineSchema.HASH.matches(it) } ?: "default").str("glassesHash", glassesHash?.takeIf { TimelineSchema.HASH.matches(it) }) }
}

data class CtxRecord(
    val why: String, val st: String, val cand: String, val conf: Float, val since: Long, val rs: List<String>, val pd: Double?, val vs: Boolean, val apply: Boolean,
    val src: Map<String, String>, val inputs: ContextInputs, val ph: PhBlock, val gl: GlBlock,
) : TimelineRecord {
    override val kind get() = TimelineSchema.CTX
    override fun write(j: JsonLine) {
        if (why !in TimelineSchema.CTX_WHY) throw TimelineSchemaViolation("why")
        j.str("why", why).str("st", st).str("cand", cand).num("conf", conf).long("since", since).strs("rs", rs).num("pd", pd).bool("vs", vs).bool("apply", apply)
        j.open("src"); src.forEach { (k, v) -> j.str(k, v) }; j.close()
        inputs.write(j)
        ph.writeFull(j); gl.writeFull(j)
    }
}

/** The decision a frame carries, with its age. */
data class FrameCtx(val st: String, val cand: String, val conf: Float, val rs: List<String>, val age: Long)

data class FrameRecord(
    val wid: String, val cap: Long?, val sid: String?, val seq: Long?, val mo: String, val dw: Boolean, val bl: Float?, val lu: Int?, val gb: Int?, val w: Int?, val mk: Boolean,
    val ctx: FrameCtx?, val ph: PhBlock?, val gl: GlBlock?,
) : TimelineRecord {
    override val kind get() = TimelineSchema.FRAME
    override fun write(j: JsonLine) {
        if (!TimelineSchema.WID.matches(wid)) throw TimelineSchemaViolation("wid") // the frame is not recorded rather than recorded under a name-shaped id
        j.str("wid", wid).long("cap", cap).str("sid", sid?.takeIf { TimelineSchema.SID.matches(it) }).long("seq", seq).str("mo", mo).bool("dw", dw)
        j.num("bl", bl).int("lu", lu).int("gb", gb).int("w", w).bool("mk", mk)
        if (ctx != null) { j.open("ctx"); j.str("st", ctx.st).str("cand", ctx.cand).num("conf", ctx.conf).strs("rs", ctx.rs).long("age", ctx.age); j.close() }
        ph?.writeShort(j); gl?.writeShort(j)
    }
}

data class HintRecord(val s: String, val sf: Float, val west: Boolean?, val ch: String?, val same: Boolean) : TimelineRecord {
    override val kind get() = TimelineSchema.HINT
    override fun write(j: JsonLine) { j.str("s", s).num("sf", sf).bool("west", west).str("ch", ch?.takeIf { TimelineSchema.HASH.matches(it) }).bool("same", same) }
}

data class SessRecord(val ev: String, val po: List<String>? = null) : TimelineRecord {
    override val kind get() = TimelineSchema.SESS
    override fun write(j: JsonLine) {
        if (ev !in TimelineSchema.SESS_EVENTS) throw TimelineSchemaViolation("ev")
        j.str("ev", ev).strs("po", po)
    }
}

object TimelineEncoder {
    /** One line (no newline), or null when the record breaks the allow-list. [tzMin] = UTC offset in minutes at write time. */
    fun encode(r: TimelineRecord, ts: Long, tzMin: Int): String? = try {
        val j = JsonLine()
        j.int("v", TimelineSchema.VERSION).str("t", r.kind).long("ts", ts).int("tz", tzMin)
        r.write(j)
        j.build()
    } catch (e: TimelineSchemaViolation) { null }
}
