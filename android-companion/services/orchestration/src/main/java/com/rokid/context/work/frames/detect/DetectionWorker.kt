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
        // an unreadable roster (scan.rosterKnown false) only holds back the names pass, the fingerprints and any wipe: every scan below still runs
        // v1.20 policy: the face index exists only while naming is in force; whatever is left (switch off, last person removed) goes
        runCatching { FaceIndexes.wipeIfNotNaming(app) }
        if (FaceIndexes.wipeOwed(app)) runCatching { FaceIndexes.get(app).flush() }     // a wipe that did not finish is retried at every run, whatever naming says now
        val vehicleOn = scan.vehicleOn; val ocrOn = scan.ocrOn; val faceOn = scan.faceOn
        if (!OnDeviceModels.enabled(app) || (!vehicleOn && !ocrOn && !faceOn)) return Result.success()
        // v1.20: the main scan no longer depends on the people. With "Recognise people by name" on and the recogniser present it also stores each face's fingerprint in the face index (faceIndexOn); the names pass below does the naming.
        val indexOn = scan.faceIndexOn
        val index = FaceIndexes.get(app)
        val ownedNow = OwnedVehiclesStore(app).all()
        val times = StageTimes()
        val pipeline = DetectionPipeline(
            detect = { rgb, w, h -> if (vehicleOn) DetectionEngines.vehicle(app).detect(rgb, w, h) else emptyList() },
            ocr = { rgb, w, h -> if (ocrOn) DetectionEngines.ocr(app).read(rgb, w, h) else emptyList() },
            owned = { ownedNow },     // read once per run: a change of plates changes the scan signature and restarts the scan
            faces = { rgb, w, h -> if (faceOn) DetectionEngines.face(app).faces(rgb, w, h).map { it.box } else emptyList() },
            // fingerprints only while naming is in force RIGHT NOW (asked for every photo: turning the switch off stops collecting at once)
            faceTemplates = if (indexOn && faceOn) { rgb, w, h -> DetectionEngines.face(app).faces(rgb, w, h, withEmbeddings = FaceNames.enabled(app)) } else null,
            times = times,
        )
        val db = MemoryGraph.get(app).db
        val frames: suspend (Long, Int) -> List<Pair<Long, com.rokid.context.memory.db.FrameEntity>> = { after, n ->
            val rows = db.frameDao().afterRow(after, n); val byId = db.frameDao().byIds(rows.map { it.id }).associateBy { it.id }
            rows.mapNotNull { r -> byId[r.id]?.let { r.rid to it } }
        }
        var refusal: DetectionDrain.Companion.Refusal? = null
        val allowed = { refusalNow(app).also { if (it != null) refusal = it } == null }
        val prefs = app.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        DetectionScan.adoptLegacyCursor(prefs, scan.signature)
        val signature = scan.signature     // the models present and the registered plates: a change restarts the scan so earlier photos are visited again (the people have their own pass)
        val runner = DetectionRunner(app, frames, ::decode, pipeline, allowed, PrefsCursor(app, ""), signature,
            done = { f -> val id = f.id; val m = db.memoryDao(); System.currentTimeMillis() - f.ts >= RECENT_MS && (!vehicleOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_DETECTOR}_${id}_") > 0) && (!ocrOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_OCR}_${id}_") > 0) && (!faceOn || m.existsFor(id, "rokid_tag_${DetectionTagWriter.SOURCE_FACE}_${id}_") > 0) },
            idAt = { row -> db.frameDao().idAt(row) },
            times = times,
            onFaces = { id, w, h, found, generation -> if (indexOn && FaceNames.enabled(app)) index.put(id, IndexedPhoto(w, h, found.mapNotNull { r -> r.embedding?.let { IndexedFace(r.box.x, r.box.y, r.box.w, r.box.h, r.box.score, it) } }), generation) },
            selfTest = { runCatching { pipeline.analyse(ByteArray(64 * 64 * 3), 64, 64); true }.getOrDefault(false) })
        // the periodic request and its chained successor must never analyse the same library twice at once
        if (!running.compareAndSet(false, true)) return Result.success()
        try {
            val started = android.os.SystemClock.elapsedRealtime()
            val o = DetectionDrain({ n -> try { runner.runOnce(n) } finally { index.flush() } }, android.os.SystemClock::elapsedRealtime, stopped = { isStopped }).drain()
            val n = o.processed; val saved = o.tagged; val analysed = o.analysed; val state = o.last.name; val stageMs = o.times.logText()
            PcLog.i(TAG, "detection run processed=$n tagged=$saved analysed=$analysed stop=$state $stageMs")     // counts, milliseconds and an enum name only: the log-content rule
            var next = DetectionDrain.next(o)
            var gateClosed = DetectionDrain.recheck(o); var progress = o.processed > 0; var namesRefused = false
            // the names pass follows the main scan (never ahead of it) while naming is in force; it has the rest of the time budget
            if (scan.naming && FaceNames.enabled(app) && (o.last == DetectionRunner.Stop.DONE || o.last == DetectionRunner.Stop.MORE)) {
                val left = DetectionDrain.BUDGET_MS - (android.os.SystemClock.elapsedRealtime() - started)     // never started with the budget spent: WorkManager would stop it mid-batch
                val n = if (left > 0) namesPass(app, scan, signature, frames, db, index, allowed, left) else null
                gateClosed = gateClosed || DetectionDrain.recheck(n); progress = progress || (n?.processed ?: 0) > 0; namesRefused = DetectionDrain.recheck(n)
                if (n != null && DetectionDrain.next(n) == DetectionDrain.Next.CHAIN) next = DetectionDrain.Next.CHAIN
                else if (n != null && next == DetectionDrain.Next.FINISHED && DetectionDrain.next(n) == DetectionDrain.Next.RETRY) next = DetectionDrain.Next.RETRY
            }
            // a short re-check only for heat or a person being changed (the mark stops the names pass without a gate); never for battery saver, the battery limit or the master switch
            val why = if (!gateClosed || next != DetectionDrain.Next.FINISHED) null else refusal ?: if (namesRefused && FaceNames.enabled(app)) DetectionDrain.Companion.Refusal.PERSON_CHANGING else null
            val rp = app.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
            val closed = rp.getInt(RECHECKS, 0)
            val delay = DetectionDrain.recheckDelayMin(why, if (progress) 0 else closed)
            rp.edit().putInt(RECHECKS, DetectionDrain.nextStillClosed(closed, progress, delay != null)).apply()
            if (delay != null) enqueueRecheck(app, delay, fromRecheck = RECHECK_NAME in tags)
            return when (next) {
                DetectionDrain.Next.CHAIN -> { enqueueChain(app); Result.success() }
                DetectionDrain.Next.RETRY -> Result.retry()
                DetectionDrain.Next.FINISHED -> Result.success()
            }
        } finally { running.set(false) }
    }

    /**
     * The names pass (v1.20): its own cursor (keys `names_*` of the same prefs) and signature (the people), photos with a face tag only, never ahead of the main scan's cursor (a photo the main scan has not reached has no face tag
     * yet). Fingerprints in the face index are matched with no photo and no model; the rest are decoded once with the face models only. Returns null when there is nothing to do.
     */
    private suspend fun namesPass(
        app: Context, scan: ScanState, mainSignature: String, frames: suspend (Long, Int) -> List<Pair<Long, com.rokid.context.memory.db.FrameEntity>>,
        db: com.rokid.context.memory.db.ContextDatabase, index: FaceIndex, allowed: () -> Boolean, budgetMs: Long,
    ): DetectionDrain.Outcome? {
        val vault = FaceVaults.get()
        val started = android.os.SystemClock.elapsedRealtime(); val deadline = started + budgetMs     // the deadline comes FIRST: housekeeping below spends from this budget
        // a reference change whose old notes could not all be deleted is finished first (it also restarts this pass); both jobs share a bounded part of the budget
        val share = DetectionDrain.housekeepingShareMs(budgetMs)
        val housekeepingOver = { android.os.SystemClock.elapsedRealtime() - started >= share }
        namesHousekeeping(app, vault, index, db, scan.unknownPart.isNotEmpty(), housekeepingOver, share, started)
        val prefs = app.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        val times = StageTimes()
        val left = deadline - android.os.SystemClock.elapsedRealtime()
        if (left <= 0) return null
        val capped: suspend (Long, Int) -> List<Pair<Long, com.rokid.context.memory.db.FrameEntity>> = { after, n ->
            val cap = DetectionScan.namesCap(prefs, mainSignature)
            if (after >= cap) emptyList() else frames(after, n).filter { it.first <= cap }
        }
        val dummy = DetectionPipeline({ _, _, _ -> emptyList() }, { _, _, _ -> emptyList() }, { emptyList() })     // never asked: the analyser below replaces the pipeline
        val runner = DetectionRunner(app, capped, ::decode, dummy, { allowed() && FaceNames.enabled(app) }, PrefsCursor(app, NAMES), scan.namesSignature,
            done = { f -> !FaceNamesPass.hasFaceTag(db.memoryDao(), f.id) },
            idAt = { row -> db.frameDao().idAt(row) },
            personPresent = { id -> FaceNamesPass.present(vault, id) { UnknownFaces.degraded(app, it) } },
            namingOn = { FaceNames.enabled(app) },
            times = times, timeUp = { android.os.SystemClock.elapsedRealtime() >= deadline },
            analyse = FaceNamesPass.analyser(index, { FaceNamesPass.peopleOrRefuse(vault) { UnknownFaces.degraded(app, it) } }, ::decode, { rgb -> DetectionEngines.face(app).faces(rgb.bytes, rgb.w, rgb.h, withEmbeddings = true) }, times, active = { FaceNames.enabled(app) }, degraded = { UnknownFaces.isDegraded(app) }, modeOk = { UnknownFaces.modePart(app) == scan.unknownPart }))
        val o = DetectionDrain({ n -> try { runner.runOnce(n) } finally { index.flush() } }, android.os.SystemClock::elapsedRealtime, budgetMs = left, batch = NAMES_BATCH, stopped = { isStopped }).drain()
        val n = o.processed; val saved = o.tagged; val analysed = o.analysed; val state = o.last.name; val stageMs = o.times.logText()
        PcLog.i(TAG, "names run processed=$n tagged=$saved analysed=$analysed stop=$state $stageMs")
        return o
    }

    /** The same rules as the caption queue: no background model work while the phone is hot (MODERATE and above), in battery saver, or at or below the user's battery limit while unplugged. Null = may run; an unknown state is the quiet reason (no short re-check). */
    private fun refusalNow(app: Context): DetectionDrain.Companion.Refusal? = runCatching {
        val bm = app.getSystemService(BatteryManager::class.java)
        DetectionDrain.refusal(
            enabled = OnDeviceModels.enabled(app),
            heatOk = com.rokid.context.work.frames.KeyframeGraph.get(app).power.mayRunBackground(com.rokid.context.work.budget.BackgroundWork.CAPTION_QUEUE),
            powerSave = app.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true,
            batteryPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100, limitPct = com.rokid.context.work.frames.KeyframeGraph.pauseLimits().phonePct, charging = bm?.isCharging == true)
    }.getOrDefault(DetectionDrain.Companion.Refusal.POWER_SAVER)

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

    /** A cursor in the shared progress prefs: [prefix] "" is the main scan, [NAMES] the names pass (its keys all start with it, so resetting one never touches the other). */
    private class PrefsCursor(app: Context, private val prefix: String) : DetectionCursor {
        private val p = app.getSharedPreferences(PROGRESS_PREFS, Context.MODE_PRIVATE)
        private fun mine(key: String) = if (prefix.isEmpty()) !key.startsWith(NAMES) else key.startsWith(prefix)
        override fun get() = p.getLong(prefix + "lastRow", 0L)
        override fun lastId() = p.getString(prefix + "lastId", "") ?: ""
        override fun setLast(row: Long, id: String) { p.edit().putLong(prefix + "lastRow", row).putString(prefix + "lastId", id).apply() }
        override fun clearFailures(frameId: String) { if (p.contains("${prefix}fail_$frameId")) p.edit().remove("${prefix}fail_$frameId").apply() }
        override fun set(row: Long) { p.edit().putLong(prefix + "lastRow", row).apply() }
        override fun signature() = p.getString(prefix + "signature", "") ?: ""
        override fun reset(signature: String) { val e = p.edit(); p.all.keys.filter { mine(it) }.forEach { e.remove(it) }; e.putString(prefix + "signature", signature).apply() }
        override fun failed(frameId: String): Int { val n = p.getInt("${prefix}fail_$frameId", 0) + 1; p.edit().putInt("${prefix}fail_$frameId", n).apply(); return n }
    }

    companion object {
        const val TAG = "PcDetect"
        const val WORK_NAME = "detection_worker"
        const val CHAIN_NAME = "detection_chain"
        /** The shared cursor's prefs (`lastRow`, `signature`): excluded from backup; the progress screens read it. */
        const val PROGRESS_PREFS = "detection_progress"
        /** The names pass's keys in the same prefs (same backup exclusion): `names_lastRow`, `names_lastId`, `names_signature`. */
        const val NAMES = "names_"
        const val NAMES_ROW = NAMES + "lastRow"
        const val NAMES_SIGNATURE = NAMES + "signature"
        private const val NAMES_BATCH = 10
        private val running = java.util.concurrent.atomic.AtomicBoolean(false)

        /** The continuation of a drain that ran out of time with photos left (replaces the finished request, like the photo index), or, with [successor] false, a first start that keeps one already queued. */
        fun enqueueChain(context: Context, successor: Boolean = true) {
            val req = androidx.work.OneTimeWorkRequestBuilder<DetectionWorker>().setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).build()
            WorkManager.getInstance(context).enqueueUniqueWork(CHAIN_NAME, if (successor) androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE else androidx.work.ExistingWorkPolicy.KEEP, req)
        }

        const val RECHECK_NAME = "detection_recheck"
        /** How many re-checks in a row found the gate still closed with no progress (the backoff step); in the progress prefs. */
        private const val RECHECKS = "recheck_closed"

        /** One delayed re-check after a run ended on a closed gate ([delayMin] minutes: 3, 6, 12, 15 while the gate stays closed). From a normal run a queued one is kept; the re-check itself replaces itself once it has run, so there is never more than one and never a tight loop. */
        fun enqueueRecheck(context: Context, delayMin: Long = DetectionDrain.RECHECK_DELAY_MIN, fromRecheck: Boolean = false) {
            val req = androidx.work.OneTimeWorkRequestBuilder<DetectionWorker>().setInitialDelay(delayMin, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build()).addTag(RECHECK_NAME).build()
            WorkManager.getInstance(context).enqueueUniqueWork(RECHECK_NAME, if (fromRecheck) androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE else androidx.work.ExistingWorkPolicy.KEEP, req)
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

/**
 * What the names pass does before it matches: finish a pending sweep and prune the index of forgotten photos. While [degraded] (some saved face unreadable for long) it does NOTHING of this: the pass only adds new notes
 * (no sweep retry, no index prune, no box upgrade, no re-check of old notes), so nothing is deleted while a reference is hidden.
 */
internal suspend fun namesHousekeeping(app: Context, vault: com.rokid.context.ai.detect.FaceVault, index: FaceIndex, db: com.rokid.context.memory.db.ContextDatabase, degraded: Boolean, housekeepingOver: () -> Boolean, share: Long, started: Long) {
    if (degraded) return
    runCatching { FaceNames.retryPendingSweeps(app, vault, housekeepingOver) }     // an explicit step budget between Forget rounds: a sweep inside NonCancellable cannot be cut by a timeout
    if (!housekeepingOver()) kotlinx.coroutines.withTimeoutOrNull(share - (android.os.SystemClock.elapsedRealtime() - started)) {
        runCatching { index.prune { ids -> db.frameDao().byIds(ids).map { it.id }.toSet() } }     // photos forgotten while the index was not listening
    }
}
