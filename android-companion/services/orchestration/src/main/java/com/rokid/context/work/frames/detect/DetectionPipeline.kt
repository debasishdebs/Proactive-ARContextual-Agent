package com.rokid.context.work.frames.detect

import com.rokid.context.ai.detect.DetectionTag
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.FaceResult
import com.rokid.context.ai.detect.OcrLine
import com.rokid.context.ai.detect.PlateMatch
import com.rokid.context.ai.detect.VehicleBox

/** A vehicle the owner registered: [type] is the detector's class name (`car`, `motorcycle`: scooters and bikes are COCO motorcycle), [registration] the plate as written. */
data class OwnedVehicle(val label: String, val type: String, val registration: String)

/** What one photo produced, as tags ready for [DetectionTagWriter]; [vehicles] and [text] come from different producers (detector, OCR). */
class PhotoAnalysis(val vehicles: List<DetectionTag>, val text: List<DetectionTag>, val people: List<DetectionTag> = emptyList(), /** v1.4.1: enrolled people found in the photo, each with the id the tag is written under. */ val names: List<NamedTag> = emptyList(), /** v1.20: the faces wide enough to count, with their fingerprints, for the face index (empty when the recogniser is not in use). */ val faceIndex: List<FaceResult> = emptyList(), /** v1.21: each matched person's reference epoch when the matching started: a write is refused when it moved since (the templates changed while this photo waited). */ val epochs: Map<String, Long> = emptyMap(), /** v1.29: set only by the names pass: whether it matched in degraded mode (null = not a names pass). */ val degraded: Boolean? = null)

/** A "Asha is in the photo" tag and the enrolled person it names (the writer's source is per person). */
class NamedTag(val personId: String, val tag: DetectionTag)

/**
 * One photo through the vehicle detector and OCR (v1.3.0 and v1.3.1): every vehicle box is read for a plate INSIDE that box only (so a plate is never credited to a neighbouring car), the verdict for the owner's registered
 * vehicles of the same kind is the best of the reads (VERIFIED over PROBABLE over UNVERIFIED), and a whole-photo OCR pass gives the scene text (flat numbers, desk numbers, signs). Pure orchestration: the detector and OCR are
 * injected, so it is tested without a model. A confident OCR read is a high-tier fact (OCR outranks a language-model description).
 */
class DetectionPipeline(
    private val detect: suspend (rgb: ByteArray, w: Int, h: Int) -> List<VehicleBox>,
    private val ocr: suspend (rgb: ByteArray, w: Int, h: Int) -> List<OcrLine>,
    private val owned: () -> List<OwnedVehicle>,
    /** v1.4.0: the faces in the photo (counted, never named); the default finds none. */
    private val faces: suspend (rgb: ByteArray, w: Int, h: Int) -> List<com.rokid.context.ai.detect.FaceBox> = { _, _, _ -> emptyList() },
    /** v1.20: the faces WITH fingerprints, asked instead of [faces] when the face index is in use (one detector pass serves the count and the index); null = count only. Names are not made here: the names pass matches the stored fingerprints. */
    private val faceTemplates: (suspend (rgb: ByteArray, w: Int, h: Int) -> List<FaceResult>)? = null,
    val times: StageTimes = StageTimes(),
) {
    suspend fun analyse(rgb: ByteArray, w: Int, h: Int): PhotoAnalysis {
        val mine = owned()
        val boxes = times.time(StageTimes.Stage.VEHICLE) { detect(rgb, w, h) }
        val readable = boxes.sortedByDescending { it.area }.take(MAX_PLATE_READS).toSet()   // a crowded street must not cost a full OCR pass per car
        val vehicles = boxes.map { box ->
            val reads = if (box in readable && mine.any { it.type == box.name }) crop(rgb, w, h, box).let { c ->
                // a read counts only when its centre lies inside the ORIGINAL vehicle box: the 8 % margin must not let the next car's plate be credited to this one
                times.time(StageTimes.Stage.PLATE) { ocr(c.rgb, c.w, c.h) }.filter { l -> val cx = c.x + (l.x1 + l.x2) / 2f; val cy = c.y + (l.y1 + l.y2) / 2f; cx >= box.x1 && cx <= box.x2 && cy >= box.y1 && cy <= box.y2 }
            } else emptyList()
            var best = PlateMatch.Verdict.UNVERIFIED; var hit: OwnedVehicle? = null
            for (o in mine) { if (o.type != box.name) continue
                for (r in reads) {
                    val v = PlateMatch.verdict(r.text, r.confidence, o.registration)
                    if (v.ordinal < best.ordinal || (hit == null && v != PlateMatch.Verdict.UNVERIFIED)) { best = v; hit = o }
                }
            }
            DetectionTags.vehicle(box, best, hit?.let { DetectionTags.Owned(it.label, PlateMatch.normalize(it.registration)) })
        }
        val text = times.time(StageTimes.Stage.OCR) { ocr(rgb, w, h) }.mapNotNull { DetectionTags.ocr(it.text, it.confidence) }
        // people are COUNTED: faces narrower than 40 px are too small to be reliable and are not counted
        val found = times.time(StageTimes.Stage.FACE) { faceTemplates?.invoke(rgb, w, h) ?: faces(rgb, w, h).map { FaceResult(it, null) } }.filter { it.box.w >= com.rokid.context.ai.detect.FaceThresholds.MIN_FACE_WIDTH_PX }
        val counted = listOfNotNull(DetectionTags.people(found.size))
        return PhotoAnalysis(vehicles, text, counted, faceIndex = found.filter { it.embedding != null })
    }

    /** The vehicle box grown by 8 % each side (as the Python spike), as its own RGB image: for the OCR call. */
    private class Crop(val rgb: ByteArray, val w: Int, val h: Int, val x: Int, val y: Int)

    private fun crop(rgb: ByteArray, w: Int, h: Int, b: VehicleBox): Crop {
        val mx = (b.x2 - b.x1) * 0.08f; val my = (b.y2 - b.y1) * 0.08f
        val x1 = (b.x1 - mx).toInt().coerceIn(0, w - 1); val y1 = (b.y1 - my).toInt().coerceIn(0, h - 1)
        val x2 = (b.x2 + mx).toInt().coerceIn(x1 + 1, w); val y2 = (b.y2 + my).toInt().coerceIn(y1 + 1, h)
        val cw = x2 - x1; val ch = y2 - y1; val out = ByteArray(cw * ch * 3)
        for (y in 0 until ch) System.arraycopy(rgb, ((y1 + y) * w + x1) * 3, out, y * cw * 3, cw * 3)
        return Crop(out, cw, ch, x1, y1)
    }

    companion object { /** At most this many vehicles per photo are read for a plate (the largest first). */ const val MAX_PLATE_READS = 3 }
}
