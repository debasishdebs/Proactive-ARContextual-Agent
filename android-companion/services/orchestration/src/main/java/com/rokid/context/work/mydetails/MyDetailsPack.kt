package com.rokid.context.work.mydetails

import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.zip.ZipInputStream

data class MyVehicle(val label: String, val kind: String, val plate: String)
data class BtDevice(val name: String, val address: String)
data class SavedPlace(val label: String, val lat: Double, val lon: Double)
data class LabelledNumber(val label: String, val value: String)
/** A person as the pack carries them: a name and the bytes of their photos. */
class ParsedPerson(val name: String, val photos: List<ByteArray>)

/** A validated pack. Deliberately not a data class: no printed form can carry the values into a log. */
class ParsedPack(val vehicles: List<MyVehicle>, val people: List<ParsedPerson>, val bluetooth: List<BtDevice>, val places: List<SavedPlace>, val numbers: List<LabelledNumber>)

enum class Refusal { TOO_BIG, TOO_MANY_ENTRIES, BAD_MANIFEST, BAD_VERSION, BAD_PATH, BAD_FILE_TYPE, MISSING_PHOTO, DUPLICATE, BAD_VALUE }

sealed interface PackResult {
    class Ok(val pack: ParsedPack) : PackResult
    class Refused(val reason: Refusal) : PackResult
}

/**
 * Reads `my-details.zip` (v1): `manifest.json` = `{"v":1,"vehicles":[{label,kind,plate}],"people":[{name,photos:[path]}],"bluetooth":[{name,address}],"places":[{label,lat,lon}],"numbers":[{label,value}]}`
 * plus the photo files it names. ANY problem refuses the whole pack: nothing is stored from a pack that is not entirely valid. The zip is read as a stream and its declared sizes are never trusted
 * (a bomb lies about them): every entry is counted as it is actually inflated. Nothing here logs.
 */
object MyDetailsPack {
    const val MAX_ZIP_BYTES = 50 * 1024 * 1024
    const val MAX_ENTRIES = 500
    const val MAX_PHOTO_BYTES = 5 * 1024 * 1024
    /** All inflated bytes together (a zip of photos is about as big unpacked as packed; this stops a bomb of many entries). */
    const val MAX_UNPACKED_BYTES = 80 * 1024 * 1024
    const val MAX_MANIFEST_BYTES = 1024 * 1024
    const val MAX_VEHICLES = 10
    const val MAX_PEOPLE = 200
    const val MAX_PHOTOS_PER_PERSON = 8
    const val MAX_BLUETOOTH = 50
    const val MAX_PLACES = 100
    const val MAX_NUMBERS = 100
    const val MANIFEST = "manifest.json"
    private const val MAX_PATH = 200
    private const val MAX_TEXT = 80
    private val PHOTO_EXT = setOf("jpg", "jpeg", "png")
    private val MAC = Regex("""[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}""")

    private class Stop(val reason: Refusal) : Exception(null, null, false, false)
    private fun stop(r: Refusal): Nothing = throw Stop(r)

    fun parse(bytes: ByteArray): PackResult = try {
        if (bytes.size > MAX_ZIP_BYTES) stop(Refusal.TOO_BIG)
        PackResult.Ok(build(unzip(bytes)))
    } catch (s: Stop) { PackResult.Refused(s.reason) }
    catch (e: java.io.IOException) { PackResult.Refused(Refusal.BAD_MANIFEST) } // not a readable zip (ZipException is one)

    /** The accepted name of a zip entry or manifest path (a trailing slash marks a folder and is kept out of the result), or a BAD_PATH stop. */
    private fun safePath(raw: String): String {
        val p = raw.removeSuffix("/")
        if (p.isEmpty() || p.length > MAX_PATH || p.any { it == '\\' || it.isISOControl() } || p.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(p)) stop(Refusal.BAD_PATH)
        if (p.split('/').any { it.isEmpty() || it == "." || it == ".." }) stop(Refusal.BAD_PATH)
        return p
    }

    private fun ext(path: String) = path.substringAfterLast('.', "").lowercase(Locale.ROOT)

    private fun looksLikeImage(b: ByteArray): Boolean =
        (b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) ||
            (b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte())

    /** The files of the zip by lower-cased name. Entry count, size and name rules are enforced while reading. */
    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>(); val seen = HashSet<String>()
        var entries = 0; var unpacked = 0L
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (++entries > MAX_ENTRIES) stop(Refusal.TOO_MANY_ENTRIES)
                val name = safePath(e.name)
                if (!seen.add(name.lowercase(Locale.ROOT))) stop(Refusal.DUPLICATE)
                if (e.isDirectory) continue
                val isManifest = name == MANIFEST
                if (!isManifest && ext(name) !in PHOTO_EXT) stop(Refusal.BAD_FILE_TYPE) // only the manifest may be json; nothing else (no nested zip, no script)
                val cap = if (isManifest) MAX_MANIFEST_BYTES else MAX_PHOTO_BYTES
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = zip.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > cap) stop(Refusal.TOO_BIG)
                    unpacked += n; if (unpacked > MAX_UNPACKED_BYTES) stop(Refusal.TOO_BIG)
                }
                val data = out.toByteArray()
                if (!isManifest && !looksLikeImage(data)) stop(Refusal.BAD_FILE_TYPE) // the name says photo, the bytes say otherwise
                files[name.lowercase(Locale.ROOT)] = data
            }
        }
        return files
    }

    private fun build(files: Map<String, ByteArray>): ParsedPack {
        val raw = files[MANIFEST] ?: stop(Refusal.BAD_MANIFEST)
        val m = try { JSONObject(String(raw, Charsets.UTF_8)) } catch (_: Exception) { stop(Refusal.BAD_MANIFEST) }
        val v = m.opt("v")
        if (v == null) stop(Refusal.BAD_MANIFEST)
        if (v !is Int || v != 1) stop(Refusal.BAD_VERSION)

        val vehicles = list(m, "vehicles", MAX_VEHICLES).map { o ->
            OwnedVehiclesStore.validate(text(o, "label"), text(o, "kind"), text(o, "plate"))?.let { MyVehicle(it.label, it.type, it.registration) } ?: stop(Refusal.BAD_VALUE)
        }
        if (vehicles.map { it.plate }.toSet().size != vehicles.size) stop(Refusal.DUPLICATE)

        val used = HashSet<String>()
        val people = list(m, "people", MAX_PEOPLE).map { o ->
            val paths = (o.opt("photos") ?: JSONArray()) as? JSONArray ?: stop(Refusal.BAD_MANIFEST)
            if (paths.length() > MAX_PHOTOS_PER_PERSON) stop(Refusal.TOO_MANY_ENTRIES)
            val photos = (0 until paths.length()).map { i ->
                val path = safePath(paths.opt(i) as? String ?: stop(Refusal.BAD_VALUE))
                if (ext(path) !in PHOTO_EXT) stop(Refusal.BAD_FILE_TYPE)
                val key = path.lowercase(Locale.ROOT)
                if (!used.add(key)) stop(Refusal.DUPLICATE) // one file, one person
                files[key] ?: stop(Refusal.MISSING_PHOTO)
            }
            ParsedPerson(text(o, "name"), photos)
        }
        if ((files.keys - MANIFEST - used).isNotEmpty()) stop(Refusal.BAD_MANIFEST) // a photo no person names: refuse rather than guess

        val bluetooth = list(m, "bluetooth", MAX_BLUETOOTH).map { o ->
            val a = text(o, "address"); if (!MAC.matches(a)) stop(Refusal.BAD_VALUE)
            BtDevice(text(o, "name"), a.uppercase(Locale.ROOT))
        }
        if (bluetooth.map { it.address }.toSet().size != bluetooth.size) stop(Refusal.DUPLICATE)

        val places = list(m, "places", MAX_PLACES).map { o ->
            val lat = (o.opt("lat") as? Number)?.toDouble(); val lon = (o.opt("lon") as? Number)?.toDouble()
            if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) stop(Refusal.BAD_VALUE)
            SavedPlace(text(o, "label"), lat, lon)
        }
        val numbers = list(m, "numbers", MAX_NUMBERS).map { o -> LabelledNumber(text(o, "label"), text(o, "value")) }
        return ParsedPack(vehicles, people, bluetooth, places, numbers)
    }

    /** The objects of the manifest array [key] (absent = none); more than [max] is TOO_MANY_ENTRIES, anything not an object BAD_MANIFEST. */
    private fun list(m: JSONObject, key: String, max: Int): List<JSONObject> {
        val a = (m.opt(key) ?: return emptyList()) as? JSONArray ?: stop(Refusal.BAD_MANIFEST)
        if (a.length() > max) stop(Refusal.TOO_MANY_ENTRIES)
        return (0 until a.length()).map { a.opt(it) as? JSONObject ?: stop(Refusal.BAD_MANIFEST) }
    }

    /** A non-blank string of at most [MAX_TEXT] characters without control characters, trimmed; BAD_VALUE otherwise. */
    private fun text(o: JSONObject, key: String): String {
        val s = (o.opt(key) as? String)?.trim() ?: stop(Refusal.BAD_VALUE)
        if (s.isEmpty() || s.length > MAX_TEXT || s.any { it.isISOControl() }) stop(Refusal.BAD_VALUE)
        return s
    }
}
