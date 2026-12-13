package com.rokid.context.core.model.activity

import com.rokid.context.core.model.context.Evidence

/**
 * The per-source inputs block of a `ctx` record (`in`): what each source last said and how old it is at [of]'s `now`.
 * A null part = no retained evidence from that source. Pure: the phone passes the hub's retained evidence.
 * This is what shows which source holds a stuck WALKING.
 */
data class ContextInputs(
    val g: G?, val ar: Ar?, val stp: Stp?, val spd: Spd?, val car: List<String>, val air: Boolean?, val w: W?, val it: It?,
) {
    data class G(val s: String, val sf: Float, val age: Long)
    /** [enter] false = the last transition was an exit. The Transition API gives no confidence: the slot is absent. */
    data class Ar(val a: String, val enter: Boolean, val age: Long)
    data class Stp(val spm: Int, val age: Long)
    data class Spd(val kmh: Float, val pr: Boolean, val age: Long, val n: Int)
    data class W(val s: String, val c: Float, val age: Long)
    data class It(val l: String, val c: Float, val age: Long)

    fun write(j: JsonLine) {
        j.open("in")
        g?.let { j.open("g"); j.str("s", it.s).num("sf", it.sf).long("age", it.age); j.close() }
        ar?.let { j.open("ar"); j.str("a", it.a).bool("en", it.enter).long("age", it.age); j.close() }
        stp?.let { j.open("stp"); j.int("spm", it.spm).long("age", it.age); j.close() }
        spd?.let { j.open("spd"); j.num("kmh", it.kmh).bool("pr", it.pr).long("age", it.age).int("n", it.n); j.close() }
        if (car.isNotEmpty()) j.strs("car", car)
        j.bool("air", air)
        w?.let { j.open("w"); j.str("s", it.s).num("c", it.c).long("age", it.age); j.close() }
        this.it?.let { x -> j.open("it"); j.str("l", x.l).num("c", x.c).long("age", x.age); j.close() }
        j.close()
    }

    companion object {
        val EMPTY = ContextInputs(null, null, null, null, emptyList(), null, null, null)

        /** Newest evidence of each kind wins; the Speed window counts every retained reading and reports the newest one. Ages are never negative. */
        fun of(evidence: Collection<Evidence>, now: Long): ContextInputs {
            var g: Evidence.GlassesMotion? = null
            var ar: Evidence.ActivityTransition? = null
            var stp: Evidence.Steps? = null
            var spd: Evidence.Speed? = null
            var spdN = 0
            val car = LinkedHashSet<String>()
            val carSeen = HashMap<String, Evidence.CarLink>()
            var air: Evidence.Airplane? = null
            var w: Evidence.WatchMotion? = null
            var ent: Evidence.Intent? = null
            for (e in evidence) when (e) {
                is Evidence.GlassesMotion -> if (g == null || e.atMs >= g.atMs) g = e
                is Evidence.ActivityTransition -> if (ar == null || e.atMs >= ar.atMs) ar = e
                is Evidence.Steps -> if (stp == null || e.atMs >= stp.atMs) stp = e
                is Evidence.Speed -> { spdN++; if (spd == null || e.atMs >= spd.atMs) spd = e }
                is Evidence.CarLink -> { val o = carSeen[e.kind.name]; if (o == null || e.atMs >= o.atMs) carSeen[e.kind.name] = e }
                is Evidence.Airplane -> if (air == null || e.atMs >= air.atMs) air = e
                is Evidence.WatchMotion -> if (w == null || e.atMs >= w.atMs) w = e
                is Evidence.Intent -> if (ent == null || e.atMs >= ent.atMs) ent = e
            }
            carSeen.entries.sortedBy { it.key }.forEach { (k, v) -> if (v.connected) car.add(k) }
            fun age(at: Long) = (now - at).coerceAtLeast(0)
            return ContextInputs(
                g = g?.let { G(it.state.name, it.stillFrac5m, age(it.atMs)) },
                ar = ar?.let { Ar(it.activity.name, it.enter, age(it.atMs)) },
                stp = stp?.let { Stp(it.stepsPerMin, age(it.atMs)) },
                spd = spd?.let { Spd(it.kmh, it.precise, age(it.atMs), spdN) },
                car = car.toList(), air = air?.on,
                w = w?.let { W(it.state.name, it.confidence, age(it.atMs)) },
                it = ent?.let { x -> It(x.label.name, x.confidence, age(x.atMs)) },
            )
        }
    }
}
