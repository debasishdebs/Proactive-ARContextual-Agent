package com.rokid.context.work.mydetails

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
/** Fake values only (Asha, Ravi, plate 23BH4235A, flat B204, desk WS412, AA:BB:CC:DD:EE:FF). */
class MyDetailsPackTest {
    private val jpg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4, 5)
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0)

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
    }.toByteArray()

    private val okManifest = """{"v":1,
        "vehicles":[{"label":"Tata Nexon","kind":"car","plate":"23 BH 4235 A"}],
        "people":[{"name":"Asha","photos":["people/asha/1.jpg","people/asha/2.png"]},{"name":"Ravi","photos":["people/ravi/1.jpeg"]}],
        "bluetooth":[{"name":"Car audio","address":"aa:bb:cc:dd:ee:ff"}],
        "places":[{"label":"Home","lat":17.4,"lon":78.5}],
        "numbers":[{"label":"Flat","value":"B204"},{"label":"Desk","value":"WS412"}]}"""

    private fun pack(manifest: String = okManifest, vararg extra: Pair<String, ByteArray>): ByteArray =
        zip("manifest.json" to manifest.toByteArray(), "people/asha/1.jpg" to jpg, "people/asha/2.png" to png, "people/ravi/1.jpeg" to jpg, *extra)

    private fun refused(bytes: ByteArray): Refusal = (MyDetailsPack.parse(bytes) as? PackResult.Refused)?.reason ?: error("expected a refusal")
    /** A zip holding only this manifest (a photo the manifest does not name is itself a refusal). */
    private fun refusedManifest(json: String) = refused(zip("manifest.json" to json.toByteArray()))

    @Test fun aValidPackIsParsedAndNormalised() {
        val p = (MyDetailsPack.parse(pack()) as PackResult.Ok).pack
        assertEquals(listOf(MyVehicle("Tata Nexon", "car", "23BH4235A")), p.vehicles)
        assertEquals(listOf("Asha", "Ravi"), p.people.map { it.name }); assertEquals(listOf(2, 1), p.people.map { it.photos.size })
        assertEquals(listOf(BtDevice("Car audio", "AA:BB:CC:DD:EE:FF")), p.bluetooth)
        assertEquals(listOf(SavedPlace("Home", 17.4, 78.5)), p.places)
        assertEquals(listOf(LabelledNumber("Flat", "B204"), LabelledNumber("Desk", "WS412")), p.numbers)
    }

    @Test fun aPackWithOnlyAManifestIsValid() {
        assertTrue(MyDetailsPack.parse(zip("manifest.json" to """{"v":1}""".toByteArray())) is PackResult.Ok)
    }

    @Test fun notAZipAndNoManifestAreBadManifest() {
        assertEquals(Refusal.BAD_MANIFEST, refused(ByteArray(300) { it.toByte() }))
        assertEquals(Refusal.BAD_MANIFEST, refused(zip("readme.jpg" to jpg)))
        assertEquals(Refusal.BAD_MANIFEST, refused(zip("manifest.json" to "not json".toByteArray())))
        assertEquals(Refusal.BAD_MANIFEST, refusedManifest("""{"v":1,"vehicles":"x"}"""))
        assertEquals(Refusal.BAD_MANIFEST, refusedManifest("""{"v":1,"vehicles":[3]}"""))
        assertEquals(Refusal.BAD_MANIFEST, refusedManifest("""{"vehicles":[]}"""))   // no version at all
    }

    @Test fun aPhotoNoOneNamesIsRefused() = assertEquals(Refusal.BAD_MANIFEST, refused(pack(extra = arrayOf("people/zed/9.jpg" to jpg))))

    @Test fun anUnknownVersionIsBadVersion() {
        assertEquals(Refusal.BAD_VERSION, refusedManifest("""{"v":2}"""))
        assertEquals(Refusal.BAD_VERSION, refusedManifest("""{"v":"1"}"""))
        assertEquals(Refusal.BAD_VERSION, refusedManifest("""{"v":1.5}"""))
    }

    @Test fun everyZipSlipAndPathTrickIsBadPath() {
        for (bad in listOf("../evil.jpg", "/abs.jpg", "a\\b.jpg", "people/../../x.jpg", "C:/x.jpg", "./x.jpg", "people//x.jpg", "people/./x.jpg", "..", "a/../b.jpg", "x\u0000.jpg")) {
            assertEquals("entry $bad", Refusal.BAD_PATH, refused(pack(extra = arrayOf(bad to jpg))))
        }
    }

    @Test fun aManifestPathTrickIsBadPath() {
        val m = { path: String -> """{"v":1,"people":[{"name":"Asha","photos":["$path"]}]}""" }
        for (bad in listOf("../x.jpg", "/x.jpg", "a\\\\b.jpg", "people/../../x.jpg")) assertEquals(bad, Refusal.BAD_PATH, refusedManifest(m(bad)))
    }

    @Test fun onlyPhotosAndTheManifestAreAllowed() {
        for (bad in listOf("run.sh", "a.exe", "nested.zip", "notes.txt", "x.gif", "extra.json", ".DS_Store", "noext")) assertEquals(bad, Refusal.BAD_FILE_TYPE, refused(pack(extra = arrayOf(bad to jpg))))
        assertEquals("a photo that is really text", Refusal.BAD_FILE_TYPE, refused(zip("manifest.json" to """{"v":1}""".toByteArray(), "p.jpg" to "hello world, not an image".toByteArray())))
        assertEquals("a nested zip named .jpg", Refusal.BAD_FILE_TYPE, refused(zip("manifest.json" to """{"v":1}""".toByteArray(), "p.jpg" to zip("a.jpg" to jpg))))
        assertEquals(Refusal.BAD_FILE_TYPE, refusedManifest("""{"v":1,"people":[{"name":"Asha","photos":["people/asha/1.gif"]}]}"""))
    }

    @Test fun aNamedPhotoThatIsNotInTheZipIsMissing() {
        assertEquals(Refusal.MISSING_PHOTO, refusedManifest("""{"v":1,"people":[{"name":"Asha","photos":["people/asha/none.jpg"]}]}"""))
    }

    @Test fun duplicatesAreRefused() {
        assertEquals("names that differ only by case", Refusal.DUPLICATE, refused(pack(extra = arrayOf("People/Asha/1.jpg" to jpg))))
        assertEquals(Refusal.DUPLICATE, refused(zip("manifest.json" to """{"v":1}""".toByteArray(), "a.jpg" to jpg, "A.JPG" to jpg)))
        assertEquals("one file for two people", Refusal.DUPLICATE, refused(zip("manifest.json" to """{"v":1,"people":[{"name":"Asha","photos":["a.jpg"]},{"name":"Ravi","photos":["a.jpg"]}]}""".toByteArray(), "a.jpg" to jpg)))
        assertEquals(Refusal.DUPLICATE, refusedManifest("""{"v":1,"vehicles":[{"label":"A","kind":"car","plate":"23BH4235A"},{"label":"B","kind":"car","plate":"23 bh-4235 a"}]}"""))
        assertEquals(Refusal.DUPLICATE, refusedManifest("""{"v":1,"bluetooth":[{"name":"A","address":"AA:BB:CC:DD:EE:FF"},{"name":"B","address":"aa:bb:cc:dd:ee:ff"}]}"""))
    }

    @Test fun badValuesAreRefused() {
        val bad = listOf(
            """{"v":1,"vehicles":[{"label":"A","kind":"car","plate":"A1"}]}""",           // plate too short, same rule as My vehicles
            """{"v":1,"vehicles":[{"label":"A","kind":"plane","plate":"23BH4235A"}]}""",
            """{"v":1,"vehicles":[{"label":" ","kind":"car","plate":"23BH4235A"}]}""",
            """{"v":1,"vehicles":[{"label":"A","kind":"car"}]}""",
            """{"v":1,"people":[{"name":"","photos":[]}]}""",
            """{"v":1,"people":[{"name":"Asha","photos":[7]}]}""",
            """{"v":1,"bluetooth":[{"name":"A","address":"not-a-mac"}]}""",
            """{"v":1,"places":[{"label":"A","lat":91,"lon":0}]}""",
            """{"v":1,"places":[{"label":"A","lat":0,"lon":181}]}""",
            """{"v":1,"places":[{"label":"A","lat":"1","lon":0}]}""",
            """{"v":1,"places":[{"label":"A","lat":1}]}""",
            """{"v":1,"numbers":[{"label":"Flat","value":""}]}""",
            """{"v":1,"numbers":[{"label":"Flat","value":"${"x".repeat(81)}"}]}""",
            """{"v":1,"numbers":[{"label":"Flat","value":null}]}""",
            """{"v":1,"numbers":[{"label":"Flat","value":"a\u0007b"}]}""",
        )
        for (m in bad) assertEquals(m, Refusal.BAD_VALUE, refusedManifest(m))
    }

    private fun many(key: String, n: Int, item: String) = """{"v":1,"$key":[${List(n) { item }.joinToString(",")}]}"""

    @Test fun theEntryLimitsAreEnforced() {
        // each limit: exactly at the limit is fine, one over is TOO_MANY_ENTRIES
        fun vehicle(i: Int) = """{"label":"V$i","kind":"car","plate":"AB12${"%04d".format(i)}"}"""
        assertTrue(MyDetailsPack.parse(zip("manifest.json" to """{"v":1,"vehicles":[${(1..10).joinToString(",") { vehicle(it) }}]}""".toByteArray())) is PackResult.Ok)
        assertEquals(Refusal.TOO_MANY_ENTRIES, refusedManifest("""{"v":1,"vehicles":[${(1..11).joinToString(",") { vehicle(it) }}]}"""))
        assertEquals(Refusal.TOO_MANY_ENTRIES, refusedManifest(many("people", 201, """{"name":"A","photos":[]}""")))
        assertTrue(MyDetailsPack.parse(zip("manifest.json" to many("people", 200, """{"name":"A","photos":[]}""").toByteArray())) is PackResult.Ok)
        assertEquals(Refusal.TOO_MANY_ENTRIES, refusedManifest(many("numbers", 101, """{"label":"A","value":"1"}""")))
        assertEquals(Refusal.TOO_MANY_ENTRIES, refusedManifest(many("places", 101, """{"label":"A","lat":1,"lon":1}""")))
        assertEquals(Refusal.TOO_MANY_ENTRIES, refusedManifest("""{"v":1,"bluetooth":[${(0..50).joinToString(",") { """{"name":"A","address":"AA:BB:CC:DD:EE:%02X"}""".format(it) }}]}"""))
        val nine = (1..9).joinToString(",") { "\"p$it.jpg\"" }
        assertEquals(Refusal.TOO_MANY_ENTRIES, refused(zip("manifest.json" to """{"v":1,"people":[{"name":"Asha","photos":[$nine]}]}""".toByteArray(), *(1..9).map { "p$it.jpg" to jpg }.toTypedArray())))
    }

    @Test fun moreThan500ZipEntriesIsRefusedBeforeAnythingIsRead() {
        val entries = (1..501).map { "f$it.jpg" to jpg }.toTypedArray()
        assertEquals(Refusal.TOO_MANY_ENTRIES, refused(zip("manifest.json" to """{"v":1}""".toByteArray(), *entries)))
    }

    @Test fun aZipOverFiftyMegabytesIsTooBigWithoutBeingOpened() {
        assertEquals(Refusal.TOO_BIG, refused(ByteArray(MyDetailsPack.MAX_ZIP_BYTES + 1)))
    }

    @Test fun aPhotoOverFiveMegabytesIsTooBig() {
        val big = ByteArray(MyDetailsPack.MAX_PHOTO_BYTES + 1).also { jpg.copyInto(it) }
        assertEquals(Refusal.TOO_BIG, refused(zip("manifest.json" to """{"v":1}""".toByteArray(), "big.jpg" to big)))
    }

    /** A zip bomb: a few kilobytes that inflate to a lot. Its sizes are never trusted: the read stops at the cap. */
    @Test fun aZipBombOfOneHugeEntryIsStoppedAtTheCap() {
        val bomb = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> z.putNextEntry(ZipEntry("manifest.json")); z.write("""{"v":1}""".toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("bomb.jpg")); z.write(jpg); val chunk = ByteArray(1 shl 20); repeat(200) { z.write(chunk) }; z.closeEntry() } }.toByteArray()   // 200 MB of zeros
        assertTrue("the zip itself is small: ${bomb.size}", bomb.size < 2 * 1024 * 1024)
        assertEquals(Refusal.TOO_BIG, refused(bomb))
    }

    @Test fun aZipBombOfManyPhotosHitsTheTotalCap() {
        val bomb = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z ->
            z.putNextEntry(ZipEntry("manifest.json")); z.write("""{"v":1}""".toByteArray()); z.closeEntry()
            val chunk = ByteArray(1 shl 20)
            for (i in 1..20) { z.putNextEntry(ZipEntry("p$i.jpg")); z.write(jpg); repeat(4) { z.write(chunk) }; z.closeEntry() }   // 20 photos of 4 MB each (each one under the photo cap) = 80 MB
        } }.toByteArray()
        assertEquals(Refusal.TOO_BIG, refused(bomb))
    }

    @Test fun aManifestThatLiesAboutSizeInsideAHugeEntryIsTooBig() {
        val big = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> z.putNextEntry(ZipEntry("manifest.json")); z.write("""{"v":1,"pad":"""".toByteArray()); repeat(2) { z.write(ByteArray(1 shl 20) { 'a'.code.toByte() }) }; z.write("\"}".toByteArray()); z.closeEntry() } }.toByteArray()
        assertEquals(Refusal.TOO_BIG, refused(big))
    }

    @Test fun aRefusedPackNeverReturnsAnyData() {
        // one bad value among many good ones refuses the whole pack
        val r = MyDetailsPack.parse(pack("""{"v":1,"vehicles":[{"label":"Tata Nexon","kind":"car","plate":"23BH4235A"}],"numbers":[{"label":"Flat","value":""}]}"""))
        assertTrue(r is PackResult.Refused)
    }
}
