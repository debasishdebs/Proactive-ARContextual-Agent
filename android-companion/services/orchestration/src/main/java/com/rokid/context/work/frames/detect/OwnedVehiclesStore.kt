package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.MyVehicle
import kotlinx.coroutines.runBlocking
import org.json.JSONArray

/**
 * The vehicles the owner registered (label, kind `car` or `motorcycle`, plate): what the plate rule checks against (v1.3.1). Personal data on this phone only: since v1.4.2 the list lives in the encrypted
 * "My details" store ([MyDetailsStore], excluded from backup and transfer, removed by Delete all), it is never logged, and it is not a memory (the tags it produces are). Unreadable data reads as no vehicles.
 * The list the v1.3 builds kept in the `owned_vehicles` prefs is moved into the store on first use and cleared.
 */
class OwnedVehiclesStore(private val context: Context, private val details: MyDetailsStore = MyDetailsStore(context.applicationContext)) {
    private val prefs get() = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(): List<OwnedVehicle> {
        migrate()
        return runBlocking { details.vehicles() }.mapNotNull { valid(OwnedVehicle(it.label, it.kind, it.plate)) }
    }

    /**
     * For the Library: a pure read (no legacy migration, nothing written) of label and kind only, never the number. A label that holds the number (ignoring case, spaces and dashes) is blanked so the number cannot show through it.
     */
    suspend fun labelsAndKinds(): List<Pair<String, String>> = details.vehicles().mapNotNull { valid(OwnedVehicle(it.label, it.kind, it.plate)) }.map { v ->
        val plate = v.registration.filter { it.isLetterOrDigit() }.uppercase()
        (if (plate.isNotEmpty() && v.label.filter { it.isLetterOrDigit() }.uppercase().contains(plate)) "" else v.label) to v.type
    }

    fun set(vehicles: List<OwnedVehicle>) { migrate(); write(vehicles) }

    private fun write(vehicles: List<OwnedVehicle>): Boolean = runBlocking { details.setVehicles(vehicles.mapNotNull(::valid).take(MAX).map { MyVehicle(it.label, it.type, it.registration) }) }

    /** The old prefs list moves over once. It is cleared only after the store has it, so a store that cannot be written yet loses nothing; a store that already holds vehicles (an imported pack) wins. */
    private fun migrate() {
        val raw = prefs.getString(KEY, null) ?: return
        val old = runCatching { JSONArray(raw).let { a -> (0 until a.length()).mapNotNull { i -> a.getJSONObject(i).let { o -> valid(OwnedVehicle(o.optString("label"), o.optString("type"), o.optString("registration"))) } } } }.getOrDefault(emptyList())
        val moved = old.isEmpty() || runBlocking { details.vehicles() }.isNotEmpty() || write(old)
        if (moved) prefs.edit().remove(KEY).commit()
    }

    private fun valid(v: OwnedVehicle): OwnedVehicle? = validate(v.label, v.type, v.registration)

    fun add(v: OwnedVehicle): Boolean { val n = validate(v.label, v.type, v.registration) ?: return false; val now = all(); if (now.size >= MAX || now.any { it.registration == n.registration }) return false; return write(now + n) }
    fun remove(index: Int) { val now = all(); if (index in now.indices) write(now.filterIndexed { i, _ -> i != index }) }

    companion object {
        /** The accepted form of a vehicle: a label, a kind (`car` or `motorcycle`: scooters and bikes are motorcycles) and a plate of 4 to 12 letters and digits (spaces and dashes are dropped); null otherwise. */
        fun validate(label: String, type: String, registration: String): OwnedVehicle? {
            val reg = com.rokid.context.ai.detect.PlateMatch.normalize(registration)
            return if (type in KINDS && reg.length in 4..12 && label.isNotBlank()) OwnedVehicle(label.trim().take(40), type, reg) else null
        }
 const val PREFS = "owned_vehicles"; private const val KEY = "list"; const val MAX = 10; val KINDS = setOf("car", "motorcycle") }
}
