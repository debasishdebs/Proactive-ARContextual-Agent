package com.rokid.context.work.frames.detect

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The vehicles the owner registered (label, kind `car` or `motorcycle`, plate): what the plate rule checks against (v1.3.1). Personal data on this phone only: its prefs file `owned_vehicles` is excluded from backup and
 * transfer, it is never logged, and it is not a memory (the tags it produces are). Malformed or unreadable data reads as no vehicles.
 */
class OwnedVehiclesStore(private val context: Context) {
    private val prefs get() = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(): List<OwnedVehicle> = runCatching {
        val a = JSONArray(prefs.getString(KEY, "[]"))
        (0 until a.length()).mapNotNull { i -> a.getJSONObject(i).let { o -> valid(OwnedVehicle(o.optString("label"), o.optString("type"), o.optString("registration"))) } }
    }.getOrDefault(emptyList())

    fun set(vehicles: List<OwnedVehicle>) {
        val a = JSONArray(); vehicles.mapNotNull(::valid).take(MAX).forEach { a.put(JSONObject().put("label", it.label).put("type", it.type).put("registration", it.registration)) }
        prefs.edit().putString(KEY, a.toString()).apply()
    }

    private fun valid(v: OwnedVehicle): OwnedVehicle? = validate(v.label, v.type, v.registration)

    fun add(v: OwnedVehicle): Boolean { val n = validate(v.label, v.type, v.registration) ?: return false; val now = all(); if (now.size >= MAX || now.any { it.registration == n.registration }) return false; set(now + n); return true }
    fun remove(index: Int) { val now = all(); if (index in now.indices) set(now.filterIndexed { i, _ -> i != index }) }

    companion object {
        /** The accepted form of a vehicle: a label, a kind (`car` or `motorcycle`: scooters and bikes are motorcycles) and a plate of 4 to 12 letters and digits (spaces and dashes are dropped); null otherwise. */
        fun validate(label: String, type: String, registration: String): OwnedVehicle? {
            val reg = com.rokid.context.ai.detect.PlateMatch.normalize(registration)
            return if (type in KINDS && reg.length in 4..12 && label.isNotBlank()) OwnedVehicle(label.trim().take(40), type, reg) else null
        }
 const val PREFS = "owned_vehicles"; private const val KEY = "list"; const val MAX = 10; val KINDS = setOf("car", "motorcycle") }
}
