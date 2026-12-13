package com.rokid.context.core.model.context

import com.rokid.context.core.model.MotionState
import kotlinx.serialization.json.*
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): replays a recorded timeline (ctx + hint rows) through ContextFusion and compares with the recorded committed state. Env PCA_SCRATCH_TIMELINE. */
class ScratchFusionReplayTest {
    private fun JsonObject.s(k: String) = this[k]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.l(k: String) = this[k]?.jsonPrimitive?.longOrNull
    private fun JsonObject.d(k: String) = this[k]?.jsonPrimitive?.doubleOrNull

    private fun replay(rows: List<JsonObject>, params: FusionParams): List<Triple<Long, ContextState, ContextState>> {
        val f = ContextFusion(params)
        val out = ArrayList<Triple<Long, ContextState, ContextState>>(); val rs = HashMap<Long, String>()
        var arAt = -1L; var stpAt = -1L; var spdAt = -1L; var wAt = -1L; var gAt = -1L
        var air = false; val cars = HashSet<CarLinkKind>(); var arAct: PhoneActivity? = null
        for (r in rows) {
            val ts = r.l("ts")!!
            when (r.s("t")) {
                "hint" -> {
                    val st = runCatching { MotionState.valueOf(r.s("s")!!) }.getOrNull() ?: continue
                    f.onEvidence(Evidence.GlassesMotion(ts, st, (r.d("sf") ?: -1.0).toFloat())); gAt = ts
                }
                "ctx" -> {
                    val i = r["in"]?.jsonObject ?: continue
                    i["ar"]?.jsonObject?.let { a ->
                        val at = ts - (a.l("age") ?: 0); val act = runCatching { PhoneActivity.valueOf(a.s("a")!!) }.getOrNull()
                        if (act != null && at != arAt) { arAt = at; f.onEvidence(Evidence.ActivityTransition(at, act, a["en"]?.jsonPrimitive?.booleanOrNull ?: true)) }
                    }
                    i["stp"]?.jsonObject?.let { a -> val at = ts - (a.l("age") ?: 0); if (at != stpAt) { stpAt = at; f.onEvidence(Evidence.Steps(at, (a.d("spm") ?: 0.0).toInt())) } }
                    i["spd"]?.jsonObject?.let { a -> val at = ts - (a.l("age") ?: 0); if (at != spdAt && (a.l("age") ?: 0) < 300_000) { spdAt = at; f.onEvidence(Evidence.Speed(at, (a.d("kmh") ?: 0.0).toFloat(), a["pr"]?.jsonPrimitive?.booleanOrNull ?: false)) } }
                    i["w"]?.jsonObject?.let { a -> val at = ts - (a.l("age") ?: 0); val ws = runCatching { WatchState.valueOf(a.s("s")!!) }.getOrNull(); if (ws != null && at != wAt) { wAt = at; f.onEvidence(Evidence.WatchMotion(at, ws, (a.d("c") ?: 0.5).toFloat())) } }
                    val a2 = i["air"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (a2 != air) { air = a2; f.onEvidence(Evidence.Airplane(ts, a2)) }
                    val now = (i["car"] as? JsonArray)?.mapNotNull { runCatching { CarLinkKind.valueOf(it.jsonPrimitive.content) }.getOrNull() }?.toSet() ?: emptySet()
                    for (k in now - cars) f.onEvidence(Evidence.CarLink(ts, k, true))
                    for (k in cars - now) f.onEvidence(Evidence.CarLink(ts, k, false))
                    cars.clear(); cars.addAll(now)
                    if (i["g"]?.jsonObject != null && gAt < 0) { val g = i["g"]!!.jsonObject; val st = runCatching { MotionState.valueOf(g.s("s")!!) }.getOrNull(); if (st != null) { gAt = ts - (g.l("age") ?: 0); f.onEvidence(Evidence.GlassesMotion(gAt, st, (g.d("sf") ?: -1.0).toFloat())) } }
                }
                else -> continue
            }
            val d = f.evaluate(ts)
            if (r.s("t") == "ctx") { println("FRR $ts ${d.state} ${d.candidate} ${d.reasons.joinToString(",") { it.name }.ifEmpty { "-" }}") }
            if (r.s("t") == "ctx") out += Triple(ts, d.state, runCatching { ContextState.valueOf(r.s("st")!!) }.getOrDefault(ContextState.UNKNOWN))
        }
        return out
    }

    private fun paramsOf(spec: String): FusionParams {
        var p = FusionParams()
        for (kv in spec.split(",").filter { it.contains("=") }) {
            val (k, v) = kv.split("="); val d = v.toDouble()
            p = when (k) {
                "enterVehicleMs" -> p.copy(enterVehicleMs = d.toLong()); "vehicleHoldMs" -> p.copy(vehicleHoldMs = d.toLong())
                "enterUnknownMs" -> p.copy(enterUnknownMs = d.toLong()); "enterRestMs" -> p.copy(enterRestMs = d.toLong())
                "stillFrac" -> p.copy(stillFrac = d.toFloat(), stillFracWithImage = minOf(d.toFloat(), p.stillFracWithImage))
                "hintBlip" -> p.copy(hintBlipStillFrac = d.toFloat()); "hintWalkMin" -> p.copy(hintWalkMinMs = d.toLong()); "hintWalkTtlMs" -> p.copy(hintWalkTtlMs = d.toLong())
                else -> error("unknown param $k")
            }
        }
        return p
    }

    @Test fun run() {
        val files = (System.getenv("PCA_SCRATCH_TIMELINES") ?: "").split(":").filter { it.isNotBlank() }
        val sets = (System.getenv("PCA_SCRATCH_PARAMS") ?: "base:").split(";").filter { it.isNotBlank() }
        if (files.isEmpty()) return
        for (file in files) {
            val rows = File(file).readLines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }.filter { it.s("t") == "ctx" || it.s("t") == "hint" }.sortedBy { it.l("ts") }
            for (set in sets) {
                val (name, spec) = set.split(":", limit = 2)
                for (t in replay(rows, paramsOf(spec))) println("FRP ${File(file).name} $name ${t.first} ${t.second}")
            }
        }
    }
}
