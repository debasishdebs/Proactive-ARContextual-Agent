package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.roster

/**
 * Which detectors can run now and what the scan is for: its [signature] changes when the models present or the registered vehicles change, which restarts the MAIN scan (vehicles, plates, text, faces) over earlier photos.
 * The enrolled people are NOT part of it (v1.20): they drive the separate names pass, whose [namesSignature] changes when someone is enrolled or removed and restarts only that pass.
 * [faceIndexOn]: fingerprints are kept only while naming is in force (the switch on, the recogniser on the phone, at least one person enrolled): they are biometric. The names signature also holds whether the face detector is present: when it arrives the main scan restarts, and so does the names pass, so photos that got their face tag late are visited.
 */
class ScanState(val vehicleOn: Boolean, val ocrOn: Boolean, val faceOn: Boolean, val enrolled: List<EnrolledPerson>, registry: Int, val faceIndexOn: Boolean = false, val rosterKnown: Boolean = true, val unknownPart: String = "", rosterSig: String? = null) {
    val naming get() = enrolled.isNotEmpty()
    val signature = "v${if (vehicleOn) 1 else 0}o${if (ocrOn) 1 else 0}f${if (faceOn) 1 else 0}r$registry"
    val namesSignature = (rosterSig ?: FaceNames.signature(enrolled)) + "f${if (faceOn) 1 else 0}" + unknownPart
}

/** The one place that works out [ScanState]: the worker runs by it and the progress screens compare the shared cursor with it. */
object DetectionScan {
    suspend fun state(app: Context): ScanState {
        var rosterKnown = true
        var unknownPart = ""; var rosterSig: String? = null
        val enrolled = if (FaceNames.enabled(app) && DetectionEngines.faceNamesReady(app)) when (val r = FaceVaults.get().roster()) { is RosterRead.Roster -> { val deg = UnknownFaces.degraded(app, r.unknown); unknownPart = UnknownFaces.modePart(app); rosterSig = UnknownFaces.rosterSignature(app, r.people, r.unknown, deg); r.people }; RosterRead.Empty -> { UnknownFaces.degraded(app, emptySet()); unknownPart = UnknownFaces.modePart(app); rosterSig = UnknownFaces.rosterSignature(app, emptyList(), emptySet(), false); emptyList() }; RosterRead.Unreadable -> { rosterKnown = false; emptyList() } } else emptyList()
        val registry = OwnedVehiclesStore(app).all().map { it.type + it.registration }.sorted().hashCode()
        return ScanState(DetectionEngines.vehicleReady(app), DetectionEngines.ocrReady(app), DetectionEngines.faceReady(app), enrolled, registry, enrolled.isNotEmpty(), rosterKnown, unknownPart, rosterSig)
    }

    /** How far the names pass may go: the main scan's position (a photo it has not reached has no face tag yet), or 0 when the main scan is restarting under another signature. */
    fun namesCap(prefs: android.content.SharedPreferences, mainSignature: String): Long = if (prefs.getString("signature", "") == mainSignature) prefs.getLong("lastRow", 0L) else 0L

    private val LEGACY = Regex("""^(v\do\df\d)n[^r]*r(-?\d+)$""")

    /** Before v1.20 the main scan's signature carried the people (`...f1n<hash>b1r<registry>`). A stored one that differs from [current] only by that part is rewritten to [current], so the update does not send a half-finished 23,000-photo scan back to photo 1. */
    fun adoptLegacyCursor(prefs: android.content.SharedPreferences, current: String) {
        val stored = prefs.getString("signature", "") ?: ""
        val m = LEGACY.matchEntire(stored) ?: return
        if (m.groupValues[1] + "r" + m.groupValues[2] == current) prefs.edit().putString("signature", current).apply()
    }
}

/** One detector's line on a progress screen: [ready] = its model files are on the phone; [tags] = how many tags of its kind exist. */
class ModelLine(val ready: Boolean, val tags: Int)

/** "N of M photos analysed": all detectors run in one pass, so they share [analysed] and [total]; [enabled] is the master switch (off = paused). */
class DetectionProgress(val analysed: Int, val total: Int, val enabled: Boolean, val vehicles: ModelLine, val text: ModelLine, val faces: ModelLine, val names: NamesProgress? = null)

/** v1.20: "N of M photos with faces" of the names pass ([done] of [total] photos that carry a face tag); null in [DetectionProgress] while naming is off or nobody is enrolled. */
class NamesProgress(val done: Int, val total: Int)

object DetectionProgressReader {
    /** The shared cursor (its position counts only while its signature is the one the next run will use: after a change the scan starts again from the first photo). Cheap: two COUNTs and three type counts. */
    suspend fun read(app: Context): DetectionProgress {
        val db = MemoryGraph.get(app).db
        val s = DetectionScan.state(app)
        val p = app.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE)
        DetectionScan.adoptLegacyCursor(p, s.signature)
        val row = if (p.getString("signature", "") == s.signature) p.getLong("lastRow", 0L) else 0L
        val namesRow = if (p.getString(DetectionWorker.NAMES_SIGNATURE, "") == s.namesSignature) p.getLong(DetectionWorker.NAMES_ROW, 0L) else 0L
        val total = db.frameDao().count()
        val dao = db.memoryDao()
        return DetectionProgress(
            analysed = if (row <= 0) 0 else db.frameDao().countUpToRow(row), total = total, enabled = OnDeviceModels.enabled(app),
            vehicles = ModelLine(s.vehicleOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.VEHICLE)),
            text = ModelLine(s.ocrOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.OCR_TEXT)),
            faces = ModelLine(s.faceOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.PERSON)),
            names = if (s.naming) NamesProgress(if (namesRow <= 0) 0 else dao.countFaceTaggedUpToRow(namesRow), dao.countFaceTagged()) else null,
        )
    }
}
