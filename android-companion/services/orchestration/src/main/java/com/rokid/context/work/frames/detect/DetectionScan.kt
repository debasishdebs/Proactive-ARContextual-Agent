package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.orchestration.forget.OnDeviceModels

/** Which detectors can run now and what the scan is for: its [signature] changes when the models present, the registered vehicles or the enrolled people change, which restarts the scan over earlier photos. */
class ScanState(val vehicleOn: Boolean, val ocrOn: Boolean, val faceOn: Boolean, val enrolled: List<EnrolledPerson>, registry: Int) {
    val naming get() = enrolled.isNotEmpty()
    val signature = "v${if (vehicleOn) 1 else 0}o${if (ocrOn) 1 else 0}f${if (faceOn) 1 else 0}${FaceNames.signature(enrolled)}r$registry"
}

/** The one place that works out [ScanState]: the worker runs by it and the progress screens compare the shared cursor with it. */
object DetectionScan {
    suspend fun state(app: Context): ScanState {
        val enrolled = if (FaceNames.enabled(app) && DetectionEngines.faceNamesReady(app)) FaceVaults.get().people() else emptyList()
        val registry = OwnedVehiclesStore(app).all().map { it.type + it.registration }.sorted().hashCode()
        return ScanState(DetectionEngines.vehicleReady(app), DetectionEngines.ocrReady(app), DetectionEngines.faceReady(app), enrolled, registry)
    }
}

/** One detector's line on a progress screen: [ready] = its model files are on the phone; [tags] = how many tags of its kind exist. */
class ModelLine(val ready: Boolean, val tags: Int)

/** "N of M photos analysed": all detectors run in one pass, so they share [analysed] and [total]; [enabled] is the master switch (off = paused). */
class DetectionProgress(val analysed: Int, val total: Int, val enabled: Boolean, val vehicles: ModelLine, val text: ModelLine, val faces: ModelLine)

object DetectionProgressReader {
    /** The shared cursor (its position counts only while its signature is the one the next run will use: after a change the scan starts again from the first photo). Cheap: two COUNTs and three type counts. */
    suspend fun read(app: Context): DetectionProgress {
        val db = MemoryGraph.get(app).db
        val s = DetectionScan.state(app)
        val p = app.getSharedPreferences(DetectionWorker.PROGRESS_PREFS, Context.MODE_PRIVATE)
        val row = if (p.getString("signature", "") == s.signature) p.getLong("lastRow", 0L) else 0L
        val total = db.frameDao().count()
        val dao = db.memoryDao()
        return DetectionProgress(
            analysed = if (row <= 0) 0 else db.frameDao().countUpToRow(row), total = total, enabled = OnDeviceModels.enabled(app),
            vehicles = ModelLine(s.vehicleOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.VEHICLE)),
            text = ModelLine(s.ocrOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.OCR_TEXT)),
            faces = ModelLine(s.faceOn, dao.countOfType(com.rokid.context.ai.detect.DetectionTags.PERSON)),
        )
    }
}
