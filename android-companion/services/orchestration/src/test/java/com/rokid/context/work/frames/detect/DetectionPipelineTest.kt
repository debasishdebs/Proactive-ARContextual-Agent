package com.rokid.context.work.frames.detect

import com.rokid.context.ai.detect.OcrLine
import com.rokid.context.ai.detect.VehicleBox
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectionPipelineTest {
    private val nexon = OwnedVehicle("Tata Nexon", "car", "23BH4235A")
    private val img = ByteArray(200 * 100 * 3); private val w = 200; private val h = 100
    private val left = VehicleBox(0f, 0f, 90f, 90f, 0.9f, 2); private val right = VehicleBox(110f, 0f, 200f, 90f, 0.85f, 2)

    /** OCR fake: a read per call decided by the call's image size, so the vehicle-crop calls and the whole-photo call can differ. */
    private fun pipeline(detect: List<VehicleBox>, perCrop: (Int) -> List<OcrLine>, whole: List<OcrLine> = emptyList(), owned: List<OwnedVehicle> = listOf(nexon), calls: MutableList<Int>? = null) =
        DetectionPipeline({ _, _, _ -> detect }, { _, cw, _ -> calls?.add(cw); if (cw == w) whole else perCrop(cw) }, { owned })
    private fun line(t: String, c: Float = 0.85f) = OcrLine(t, c, 20, 20, 40, 30)   // a read well inside the crop

    @Test fun onlyTheCarThatCarriesThePlateIsVerified() = runBlocking {
        var n = 0
        val a = pipeline(listOf(left, right), { if (n++ == 0) listOf(line("23BH4235A")) else emptyList() }).analyse(img, w, h)
        assertEquals(listOf("Your Tata Nexon (23BH4235A) is in the photo", "A car is in the photo"), a.vehicles.map { it.text })
    }

    @Test fun aMisreadPlateIsProbablyYoursNotVerified() = runBlocking {
        val a = pipeline(listOf(left), { listOf(line("23BH42352")) }).analyse(img, w, h)
        assertEquals("Probably your Tata Nexon (23BH4235A) is in the photo", a.vehicles.single().text)
    }

    @Test fun anUnregisteredKindIsNeverReadForAPlate() = runBlocking {
        val calls = mutableListOf<Int>()
        val bike = VehicleBox(10f, 10f, 80f, 90f, 0.8f, 3)
        val a = pipeline(listOf(bike), { listOf(line("23BH4235A")) }, calls = calls).analyse(img, w, h)
        assertEquals(listOf("A motorcycle is in the photo"), a.vehicles.map { it.text }); assertEquals("only the whole-photo OCR ran", listOf(w), calls)
    }

    @Test fun aRegisteredMotorcycleIsVerifiedByItsOwnPlate() = runBlocking {
        val scooter = OwnedVehicle("Honda Activa", "motorcycle", "TS09AB1234"); val bike = VehicleBox(10f, 10f, 80f, 90f, 0.8f, 3)
        val a = pipeline(listOf(bike), { listOf(line("TS 09 AB 1234")) }, owned = listOf(scooter)).analyse(img, w, h)
        assertEquals("Your Honda Activa (TS09AB1234) is in the photo", a.vehicles.single().text)
    }

    @Test fun sceneTextBecomesHighTierOcrTagsAndNoiseIsDropped() = runBlocking {
        val a = pipeline(emptyList(), { emptyList() }, whole = listOf(line("B204", 0.8f), line("WS412", 0.85f), line("x", 0.95f), line("DESK", 0.4f))).analyse(img, w, h)
        assertEquals(listOf("Text in the photo: B204", "Text in the photo: WS412"), a.text.map { it.text }); assertTrue(a.text.all { it.highTier })
    }

    @Test fun noVehiclesAndNoTextGivesNothing() = runBlocking {
        val a = pipeline(emptyList(), { emptyList() }).analyse(img, w, h)
        assertTrue(a.vehicles.isEmpty() && a.text.isEmpty())
    }

    /** Review: car A's crop (8 % margin) reaches the plate of car B next to it; the read must not verify A. */
    @Test fun aPlateInTheMarginBelongsToTheNeighbourNotToThisCar() = runBlocking {
        val a = VehicleBox(10f, 0f, 100f, 90f, 0.9f, 2)
        // the crop starts at x=2 and the fake OCR reports the plate at crop x=100..105: centre 104.5, outside A (x <= 100)
        val p = DetectionPipeline({ _, _, _ -> listOf(a) }, { _, cw, _ -> if (cw == w) emptyList() else listOf(OcrLine("23BH4235A", 0.9f, 100, 10, 105, 20)) }, { listOf(nexon) }).analyse(img, w, h)
        assertEquals("A car is in the photo", p.vehicles.single().text)
    }

    @Test fun onlyTheLargestVehiclesAreReadForAPlate() = runBlocking {
        val many = (0 until 6).map { VehicleBox(it * 30f, 0f, it * 30f + 28f - it, 90f, 0.8f, 2) }   // decreasing widths
        var reads = 0
        DetectionPipeline({ _, _, _ -> many }, { _, cw, _ -> if (cw != w) reads++; emptyList() }, { listOf(nexon) }).analyse(img, w, h)
        assertEquals(DetectionPipeline.MAX_PLATE_READS, reads)
    }

    @Test fun peopleAreCountedNotNamedAndSmallFacesAreIgnored() = runBlocking {
        fun face(wd: Float) = com.rokid.context.ai.detect.FaceBox(0f, 0f, wd, wd, 0.9f, FloatArray(10))
        val a = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() }, { _, _, _ -> listOf(face(80f), face(60f), face(30f)) }).analyse(img, w, h)
        assertEquals(listOf("2 people are in the photo"), a.people.map { it.text })
        val none = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() }, { _, _, _ -> listOf(face(30f)) }).analyse(img, w, h)
        assertTrue(none.people.isEmpty())
    }

    // ---- v1.20 face index ----
    private fun face(x: Float, e: FloatArray?, w: Float = 80f) = com.rokid.context.ai.detect.FaceResult(com.rokid.context.ai.detect.FaceBox(x, 0f, w, w, 0.9f, FloatArray(10)), e)
    private fun indexing(templates: List<com.rokid.context.ai.detect.FaceResult>?, counted: List<com.rokid.context.ai.detect.FaceBox> = emptyList(), asked: MutableList<String>? = null, times: StageTimes = StageTimes()) =
        DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() }, faces = { _, _, _ -> asked?.add("count"); counted },
            faceTemplates = templates?.let { t -> { _, _, _ -> asked?.add("templates"); t } }, times = times)

    @Test fun withoutTheIndexFacesAreOnlyCountedAndNoFingerprintIsMade() = runBlocking {
        val asked = mutableListOf<String>()
        val a = indexing(null, counted = listOf(face(0f, null).box, face(100f, null).box), asked = asked).analyse(img, w, h)
        assertEquals(listOf("2 people are in the photo"), a.people.map { it.text }); assertEquals(emptyList<Any>(), a.faceIndex); assertEquals(listOf("count"), asked)
    }

    @Test fun withTheIndexOneDetectorPassGivesTheCountAndTheFingerprints() = runBlocking {
        val asked = mutableListOf<String>()
        val a = indexing(listOf(face(0f, floatArrayOf(1f, 0f)), face(100f, floatArrayOf(0f, 1f))), asked = asked).analyse(img, w, h)
        assertEquals(listOf("2 people are in the photo"), a.people.map { it.text }); assertEquals(2, a.faceIndex.size); assertEquals(listOf("templates"), asked)
        assertEquals("names are made by the names pass, never here", emptyList<String>(), a.names.map { it.tag.text })
    }

    @Test fun aSmallFaceIsNeitherCountedNorIndexed() = runBlocking {
        val a = indexing(listOf(face(0f, floatArrayOf(1f, 0f), w = 30f))).analyse(img, w, h)
        assertEquals(emptyList<String>(), a.people.map { it.text }); assertEquals(emptyList<Any>(), a.faceIndex)
    }

    @Test fun eachStageIsTimedWithTheInjectedClock() = runBlocking {
        var now = 0L; val times = StageTimes { now }
        val p = DetectionPipeline({ _, _, _ -> now += 7; listOf(left) }, { _, _, _ -> now += 5; emptyList() }, { listOf(nexon) },
            faceTemplates = { _, _, _ -> now += 11; emptyList() }, times = times)
        p.analyse(img, w, h)
        val t = times.snapshot()
        assertEquals(7L, t[StageTimes.Stage.VEHICLE]); assertEquals("one plate read in the box", 5L, t[StageTimes.Stage.PLATE]); assertEquals(5L, t[StageTimes.Stage.OCR]); assertEquals(11L, t[StageTimes.Stage.FACE])
        assertEquals("decodeMs=0 vehMs=7 plateMs=5 ocrMs=5 faceMs=11 matchMs=0 writeMs=0", t.logText())
    }
}
