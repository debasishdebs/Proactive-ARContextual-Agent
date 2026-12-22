package com.rokid.context.work.mydetails

import com.rokid.context.work.library.ObjectLibrary

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

enum class DetailKind { VEHICLES, PEOPLE, BLUETOOTH, PLACES, NUMBERS }

/** A person in the store: [photos] is how many photos [MyDetailsStore.photo] has for them. */
data class MyPerson(val id: String, val name: String, val photos: Int)

data class DetailCounts(val vehicles: Int = 0, val people: Int = 0, val photos: Int = 0, val bluetooth: Int = 0, val places: Int = 0, val numbers: Int = 0, /** Library objects (ids under `objects/`): Wipe my details removes them, so they count. */ val objects: Int = 0) {
    val total get() = vehicles + people + bluetooth + places + numbers + objects
}

/**
 * The owner's personal details (vehicles, people with photos, Bluetooth devices, places, labelled numbers), kept only in a [SecureStore]. The app ships with none of it: it comes from an imported pack.
 *
 * Entries live in a generation: `g<n>/vehicles`, `g<n>/people/<id>/meta`, `g<n>/people/<id>/photo-<i>`, ... and the plain entry `current` says which generation is live. An import writes the next generation
 * completely and only then moves `current` (one small atomic write), so a failed import leaves the old details untouched; the old generation is deleted afterwards. Nothing here logs a value.
 */
class MyDetailsStore(context: Context, private val store: SecureStore = KeystoreSecureStore(context)) {

    suspend fun vehicles(): List<MyVehicle> = readList(VEHICLES) { MyVehicle(it.optString("label"), it.optString("kind"), it.optString("plate")) }
    suspend fun bluetooth(): List<BtDevice> = readList(BLUETOOTH) { BtDevice(it.optString("name"), it.optString("address")) }
    suspend fun places(): List<SavedPlace> = readList(PLACES) { SavedPlace(it.optString("label"), it.optDouble("lat"), it.optDouble("lon")) }
    suspend fun numbers(): List<LabelledNumber> = readList(NUMBERS) { LabelledNumber(it.optString("label"), it.optString("value")) }

    /** Replaces the vehicle list (the "My vehicles" card edits it). False when it could not be stored; the old list is then still there. */
    suspend fun setVehicles(list: List<MyVehicle>): Boolean = lock.withLock {
        val a = JSONArray(); list.forEach { a.put(JSONObject().put("label", it.label).put("kind", it.kind).put("plate", it.plate)) }
        putOk("g${gen()}/$VEHICLES", a.toString().toByteArray())
    }

    suspend fun people(): List<MyPerson> = lock.withLock {
        val g = gen()
        store.names("g$g/people/").filter { it.endsWith("/meta") }.mapNotNull { n ->
            val id = n.removePrefix("g$g/people/").removeSuffix("/meta")
            runCatching { JSONObject(String(store.get(n)!!)).let { MyPerson(id, it.getString("name"), it.getInt("photos")) } }.getOrNull()
        }.sortedBy { it.id.removePrefix("p").toIntOrNull() ?: Int.MAX_VALUE }
    }

    /** The bytes of photo [n] (from 0) of person [personId], or null. */
    suspend fun photo(personId: String, n: Int): ByteArray? = lock.withLock { store.get("g${gen()}/people/$personId/photo-$n") }

    suspend fun counts(): DetailCounts {
        val ppl = people()
        return DetailCounts(vehicles().size, ppl.size, ppl.sumOf { it.photos }, bluetooth().size, places().size, numbers().size, store.names("objects/").map { it.removePrefix("objects/").substringBefore('/') }.distinct().size)
    }

    /**
     * Replaces everything with [pack]: the next generation is written in full, then switched on. False (and the old details kept) when anything could not be stored.
     */
    suspend fun import(pack: ParsedPack): Boolean = lock.withLock {
        val old = liveGen() ?: return@withLock false     // an unreadable pointer: the live pack is unknown, so nothing is replaced or retired
        val next = old + 1; val p = "g$next/"
        try {
            put(p + VEHICLES, JSONArray().also { a -> pack.vehicles.forEach { a.put(JSONObject().put("label", it.label).put("kind", it.kind).put("plate", it.plate)) } })
            put(p + BLUETOOTH, JSONArray().also { a -> pack.bluetooth.forEach { a.put(JSONObject().put("name", it.name).put("address", it.address)) } })
            put(p + PLACES, JSONArray().also { a -> pack.places.forEach { a.put(JSONObject().put("label", it.label).put("lat", it.lat).put("lon", it.lon)) } })
            put(p + NUMBERS, JSONArray().also { a -> pack.numbers.forEach { a.put(JSONObject().put("label", it.label).put("value", it.value)) } })
            pack.people.forEachIndexed { i, person ->
                val id = "p${i + 1}"
                person.photos.forEachIndexed { n, bytes -> store.put("${p}people/$id/photo-$n", bytes) }
                put("${p}people/$id/meta", JSONObject().put("name", person.name).put("photos", person.photos.size))
            }
            store.put(CURRENT, next.toString().toByteArray()) // the swap
        } catch (e: kotlinx.coroutines.CancellationException) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { runCatching { dropGeneration(next) } }; throw e     // a failing cleanup never replaces the cancellation
        } catch (_: Exception) {
            runCatching { dropGeneration(next) }; return@withLock false
        }
        // the swap committed: a failure to remove the OLD copy does not undo it. It is remembered and retried ([retryCleanup]).
        try { dropOthers(next); cleanupOwed = false } catch (e: kotlinx.coroutines.CancellationException) { cleanupOwed = true; throw e } catch (_: Exception) { cleanupOwed = true }
        true
    }

    /** Removes one entry: a person by id, or the item at index [id] (as text) of a list kind. False when there is no such entry. */
    suspend fun remove(kind: DetailKind, id: String): Boolean = lock.withLock {
        val g = gen()
        when (kind) {
            DetailKind.PEOPLE -> {
                val mine = store.names("g$g/people/$id/")
                deleteAll(mine); mine.isNotEmpty()
            }
            else -> {
                val name = "g$g/${listName(kind)}"; val a = readArray(name); val i = id.toIntOrNull() ?: return@withLock false
                if (i !in 0 until a.length()) return@withLock false
                val kept = JSONArray().also { n -> (0 until a.length()).filter { it != i }.forEach { n.put(a.get(it)) } }
                putOk(name, kept.toString().toByteArray())
            }
        }
    }

    /** Removes every entry of [kind]. */
    suspend fun clear(kind: DetailKind): Unit = lock.withLock {
        val g = gen()
        if (kind == DetailKind.PEOPLE) deleteAll(store.names("g$g/people/")) else store.delete("g$g/${listName(kind)}")
    }

    /** Deletes everything in the store, the generation pointer and any enrolled faces included (Delete all). */
    suspend fun wipe() = lock.withLock { store.wipe() }

    /** "Wipe my details": the pack's entries and the Library's objects (`objects/`, owner-supplied details too). Enrolled faces (`faces/`) are kept: they have their own Remove in Settings > People, which also deletes the notes that name them. */
    suspend fun wipeDetails() = lock.withLock {
        val listed = store.names("").filter { !it.startsWith("faces/") && !it.startsWith("faceindex/") }
        // Library objects are also removed by every file name they can have: a photo whose header is unreadable is not in the listing
        val objectFiles = listed.filter { it.startsWith(ObjectLibrary.PREFIX) }.map { it.removePrefix(ObjectLibrary.PREFIX).substringBefore('/') }.distinct().flatMap { ObjectLibrary.allNames(it) }
        deleteAll((listed + objectFiles).distinct())
    }

    private suspend fun gen(): Int = store.get(CURRENT)?.let { String(it).toIntOrNull() } ?: 0

    private suspend fun put(name: String, json: Any) = store.put(name, json.toString().toByteArray())

    private suspend fun putOk(name: String, bytes: ByteArray): Boolean = try { store.put(name, bytes); true } catch (_: Exception) { false }

    private fun listName(kind: DetailKind) = when (kind) { DetailKind.VEHICLES -> VEHICLES; DetailKind.BLUETOOTH -> BLUETOOTH; DetailKind.PLACES -> PLACES; DetailKind.NUMBERS -> NUMBERS; DetailKind.PEOPLE -> error("people are not a list") }

    private suspend fun readArray(name: String): JSONArray = runCatching { JSONArray(String(store.get(name) ?: return JSONArray())) }.getOrDefault(JSONArray())

    private suspend fun <T> readList(name: String, map: (JSONObject) -> T): List<T> = lock.withLock {
        val a = readArray("g${gen()}/$name")
        (0 until a.length()).mapNotNull { runCatching { map(a.getJSONObject(it)) }.getOrNull() }
    }

    private suspend fun dropGeneration(g: Int) = deleteAll(store.names("g$g/"))

    /** Deletes every name, each on its own (one that cannot be deleted stops nothing), then throws the first failure. Cancellation is never swallowed. */
    private suspend fun deleteAll(names: List<String>) {
        var failure: Exception? = null
        for (n in names) try { store.delete(n) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (failure == null) failure = e }
        failure?.let { throw it }
    }

    /** True when the last import committed but its old copy could not be removed yet. */
    fun cleanupOwed(): Boolean = cleanupOwed

    /** Retries the removal of any old copy a committed import left behind (also after a restart). Never throws (cancellation aside). */
    suspend fun retryCleanup() = lock.withLock {
        val live = liveGen() ?: return@withLock     // the pointer cannot be read right now: NOTHING is deleted (it would take the live pack with it); tried again later
        try { dropOthers(live); cleanupOwed = false } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }     // always, not only when the flag is set: a restart forgets the flag
    }

    /** The live generation, 0 when there is definitely none yet, or null when the pointer is unreadable or corrupt (never treated as 0: that would make every real generation look retired). */
    private suspend fun liveGen(): Int? = when (val r = store.getChecked(CURRENT)) {
        is StoreRead.Data -> String(r.bytes).toIntOrNull()
        StoreRead.Absent -> 0
        StoreRead.Corrupt, StoreRead.Unreadable -> null
    }

    /** Everything that is not the live generation (an old one after a swap, or a half-written one after a crash). */
    private suspend fun dropOthers(live: Int) = deleteAll(store.names("g").filter { !it.startsWith("g$live/") })

    private companion object {
        const val CURRENT = "current"
        @Volatile var cleanupOwed = false
        const val VEHICLES = "vehicles"
        const val BLUETOOTH = "bluetooth"
        const val PLACES = "places"
        const val NUMBERS = "numbers"
        /** One lock for every instance: callers create a store per use. */
        val lock = Mutex()
    }
}
