package com.rokid.context.work.frames.detect

import android.content.Context
import android.graphics.BitmapFactory
import android.os.BatteryManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rokid.context.core.log.PcLog
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.orchestration.forget.OnDeviceModels
import java.util.concurrent.TimeUnit

/**
 * Runs vehicle detection, plate checks and scene OCR over the kept frames (v1.3): only while "Use on-device models" is on, the models are downloaded, the battery is not low and the phone is not hot. A few frames per run,
 * resumed by the periodic schedule; a busy model budget or a model that is not there simply ends the run until the next one. Logs counts only.
 */
class DetectionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext
        val scan = DetectionScan.state(app)
        val vehicleOn = scan.vehicleOn; val ocrOn = scan.ocrOn; val faceOn = scan.faceOn
        if (!OnDeviceModels.enabled(app) || (!vehicleOn && !ocrOn && !faceOn)) return Result.success()
        // naming needs the switch, the recogniser file AND at least one enrolled person; the people are read once per run (the scan signature changes when they change)
        val vault = FaceVaults.get()
        val naming = scan.naming
        val ownedNow = OwnedVehiclesStore(app).all()
        val pipeline = DetectionPipeline(
            detect = { rgb, w, h -> if (vehicleOn) DetectionEngines.vehicle(app).detect(rgb, w, h) else emptyList() },
            ocr = { rgb, w, h -> if (ocrOn) DetectionEngines.ocr(app).read(rgb, w, h) else emptyList() },
            owned = { ownedNow },     // read once per run: a change of plates changes the scan signature and restarts the scan
            faces = { rgb, w, h -> if (faceOn) DetectionEngines.face(app).faces(rgb, w, h).map { it.box } else emptyList() },
            people = { vault.people() }, nameFaces = { FaceNames.enabled(app) && naming },     // asked for every photo: turning the switch off stops naming at once
            faceTemplates = { rgb, w, h -> DetectionEngines.face(app).faces(rgb, w, h, withEmbeddings = true) },
        )
        val db = MemoryGraph.get(app).db
        val frames: suspend (Long, Int) -> List<Pair<Long, com.rokid.context.memory.db.FrameEntity>> = { after, n ->
            val rows = db.frameDao().afterRow(after, n); val byId = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }
            rows.mapNotNull { r -> byId[r.id]?.let { r.rid to it } }
        }
        val signature = scan.signature     // the models present, the registered plates and the enrolled people: a change restarts the scan so earlier photos are visited again
        val runner = DetectionRunner(app, frames, ::decode, pipeline, { OnDeviceModels.enabled(app) && mayRun(app) }, PrefsCursor(app), signature,
            done = { f -> val id = f.id; val m = db.memoryDao(); System.currentTimeMillis() - f.ts >= RECENT_MS && (!vehicleOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_DETECTOR}_${id}_") > 0) && (!ocrOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_OCR}_${id}_") > 0) && (!faceOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_FACE}_${id}_") > 0) && !naming },   // naming leaves no row for a photo without a match, so a scan for the current people is never skipped
            idAt = { row -> db.frameDao().idAt(row) },
            personPresent = { id -> !FaceNames.isRemoving(id) && vault.people().any { it.id == id } },
            namingOn = { FaceNames.enabled(app) },
            selfTest = { runCatching { pipeline.analyse(ByteArray(64 * 64 * 3), 64, 64); true }.getOrDefault(false) })
        // the periodic request and its chained successor must never analyse the same library twice at once
        if (!running.compareAndSet(false, true)) return Result.success()
        try {
            val o = DetectionDrain(runner::runOnce, android.os.SystemClock::elapsedRealtime, stopped = { isStopped }).drain()
            val n = o.processed; val saved = o.tagged; val state = o.last.name
            PcLog.i(TAG, "detection run processed=$n tagged=$saved stop=$state")     // counts and an enum name only: the log-content rule
            return when (DetectionDrain.next(o)) {
                DetectionDrain.Next.CHAIN -> { enqueueChain(app); Result.success() }
                DetectionDrain.Next.RETRY -> Result.retry()
                DetectionDrain.Next.FINISHED -> Result.success()
            }
        } finally { running.set(false) }
    }

    /** The same rules as the caption queue: no background model work while the phone is hot (MODERATE and above), in battery saver, or at or below the user's battery limit while unplugged. */
    private fun mayRun(app: Context): Boolean = runCatching {
        val bm = app.getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val charging = bm?.isCharging == true
        val limit = com.rokid.context.work.frames.KeyframeGraph.pauseLimits().phonePct
        com.rokid.context.work.frames.KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.CAPTION_QUEUE) &&
            app.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode != true &&
            !(limit > 0 && pct in 0..limit && !charging)
    }.getOrDefault(false)

    /** JPEG to R,G,B bytes through the app's own frame reader (an encrypted photo is unsealed), shrunk so the longer side is at most about 1,280 px. Null = not a readable image. */
    private fun decode(path: String): Rgb? {
        val bytes = com.rokid.context.memory.frames.FrameImages.readBytes(path) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }.also { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }
        if (bounds.outWidth <= 0) return null
        var sample = 1; while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1280) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val w = bmp.width; val h = bmp.height; val px = IntArray(w * h); bmp.getPixels(px, 0, w, 0, 0, w, h); bmp.recycle()
        val out = ByteArray(w * h * 3)
        for (i in px.indices) { out[i * 3] = (px[i] shr 16).toByte(); out[i * 3 + 1] = (px[i] shr 8).toByte(); out[i * 3 + 2] = px[i].toByte() }
        return Rgb(out, w, h)
    }

    private class PrefsCursor(app: Context) : DetectionCursor {
        private val p = app.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        override fun get() = p.getLong("lastRow", 0L)
        override fun lastId() = p.getString("lastId", "") ?: ""
        override fun setLast(row: Long, id: String) { p.edit().putLong("lastRow", row).putString("lastId", id).apply() }
        override fun clearFailures(frameId: String) { if (p.contains("fail_$frameId")) p.edit().remove("fail_$frameId").apply() }
        override fun set(row: Long) { p.edit().putLong("lastRow", row).apply() }
        override fun signature() = p.getString("signature", "") ?: ""
        override fun reset(signature: String) { p.edit().clear().putString("signature", signature).apply() }
        override fun failed(frameId: String): Int { val n = p.getInt("fail_$frameId", 0) + 1; p.edit().putInt("fail_$frameId", n).apply(); return n }
    }

    companion object {
        const val TAG = "PcDetect"
        const val WORK_NAME = "detection_worker"
        const val CHAIN_NAME = "detection_chain"
        /** The shared cursor's prefs (`lastRow`, `signature`): excluded from backup; the progress screens read it. */
        const val PROGRESS_PREFS = "detection_progress"
        private val running = java.util.concurrent.atomic.AtomicBoolean(false)

        /** The continuation of a drain that ran out of time with photos left (replaces the finished request, like the photo index), or, with [successor] false, a first start that keeps one already queued. */
        fun enqueueChain(context: Context, successor: Boolean = true) {
            val req = androidx.work.OneTimeWorkRequestBuilder<DetectionWorker>().setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork(CHAIN_NAME, if (successor) androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE else androidx.work.ExistingWorkPolicy.KEEP, req)
        }

        /** Frames younger than this are never passed by the "already tagged" shortcut: they are re-analysed (cheap, few) so the writer can still request their Moment rebuild. */
        const val RECENT_MS = 2L * 3600 * 1000
        /** Called at app start and when the master switch goes on: a periodic run (every 15 minutes) with the battery-not-low constraint; the worker itself refuses while the switch is off. */
        fun ensureScheduled(context: Context) {
            val req = PeriodicWorkRequestBuilder<DetectionWorker>(15, TimeUnit.MINUTES).setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
            enqueueChain(context, successor = false)     // start draining now; the worker ends at once while the switch is off
        }
    }
}
