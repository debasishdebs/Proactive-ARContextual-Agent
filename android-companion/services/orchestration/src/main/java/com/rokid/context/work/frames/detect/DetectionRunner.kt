package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.orchestration.MemoryWipe

/** A decoded photo: R,G,B bytes. */
class Rgb(val bytes: ByteArray, val w: Int, val h: Int)

/**
 * Where the worker stopped reading frames: the insertion order (row id) of the last frame it handled, the SIGNATURE of the models that were available (a model arriving later resets the cursor, so frames handled without it
 * are visited again: the write-once tags make that safe), and how often one frame failed.
 */
interface DetectionCursor {
    fun get(): Long
    fun set(row: Long)
    fun signature(): String
    fun reset(signature: String)
    /** Counts one failure of [frameId] and returns how many it has had. */
    fun failed(frameId: String): Int
    fun clearFailures(frameId: String)
    /** The frame id seen at the cursor's row: when the row now holds another frame (a deleted tail whose rowid was reused, Delete all) the cursor is stale and the run starts over. */
    fun lastId(): String
    fun setLast(row: Long, id: String)
}

/**
 * One batch of the detection work (v1.3.0/v1.3.1): the next kept frames in time order are decoded, analysed by the [DetectionPipeline] (vehicles, plates, scene text) and tagged by the [DetectionTagWriter], each frame fenced
 * by the wipe generation captured BEFORE its photo is read. The cursor moves past a frame once it was handled (tagged, or found to have nothing, or its file is gone); a frame the pipeline could not run (switch off, models busy or
 * missing) stops the batch WITHOUT moving the cursor so it is tried again. Nothing is logged but counts.
 */
class DetectionRunner(
    private val context: Context,
    private val frames: suspend (afterRow: Long, limit: Int) -> List<Pair<Long, FrameEntity>>,
    private val decode: (path: String) -> Rgb?,
    private val pipeline: DetectionPipeline,
    private val allowed: () -> Boolean,
    private val cursor: DetectionCursor,
    private val signature: String = "",
    /** True when every active producer already tagged this frame (its rows exist): the frame is passed without running a model. */
    private val done: suspend (frame: FrameEntity) -> Boolean = { false },
    /** The id of the frame stored at insertion position [row], or null. */
    private val idAt: suspend (row: Long) -> String? = { null },
    /** True when the models work: a tiny synthetic photo goes through the pipeline. Asked after a FIRST-frame failure to tell a bad frame from a model-wide failure. */
    private val selfTest: suspend () -> Boolean = { true },
    /** v1.4.1: whether an enrolled person still exists. Asked right before and after a name is written: a person removed meanwhile never keeps a note. */
    private val personPresent: suspend (personId: String) -> Boolean = { true },
    /** v1.12: whether naming is in force RIGHT NOW (the switch and the master switch), asked before every name write: turning it off mid-run stops names at once. */
    private val namingOn: () -> Boolean = { true },
    /** The in-place box upgrade of an older name note (a test seam; production writes through [DetectionTagWriter.addBoxInPlace]). */
    private val addBox: suspend (frameId: String, source: String, boxToken: String, generation: Long) -> DetectionTagWriter.Upgrade = { fid, src, tok, gen -> DetectionTagWriter.addBoxInPlace(context, fid, src, tok, gen) },
    /** v1.20: where the milliseconds of decoding and of the tag writes are counted (the pipeline and the names pass hold the same instance for their stages). */
    private val times: StageTimes = StageTimes(),
    /** v1.20: keeps the faces of a photo in the face index; [generation] was captured before the photo was read. */
    private val onFaces: suspend (frameId: String, w: Int, h: Int, faces: List<com.rokid.context.ai.detect.FaceResult>, generation: Long) -> Unit = { _, _, _, _, _ -> },
    /** v1.20: replaces "decode, then run the [pipeline]" (the names pass reads the fingerprints of a photo that is already indexed and decodes nothing); null = no result for this frame. */
    private val analyse: (suspend (frame: FrameEntity) -> PhotoAnalysis?)? = null,
    /** v1.21: true when the worker's time budget is spent; asked before every photo (a batch of face analyses must not run past the budget), and ends the run as [Stop.MORE]. */
    private val timeUp: () -> Boolean = { false },
) {
    /** [MORE]: the per-run limit was reached and frames remain (run again); [DONE]: nothing is left to analyse (or a Delete all restarted the table). */
    enum class Stop { DONE, MORE, NOT_ALLOWED, BUSY, MODELS_MISSING, FAILED }
    /** [analysed] = photos a model actually ran on (not the ones passed as already done); [times] = this batch's milliseconds per stage. */
    class Result(val processed: Int, val tagged: Int, val stop: Stop, val analysed: Int = 0, val times: StageTimes.Snapshot = StageTimes.Snapshot())

    suspend fun runOnce(limit: Int = 8): Result {
        var processed = 0; var tagged = 0; var analysed = 0
        val t0 = times.snapshot()
        fun result(stop: Stop) = Result(processed, tagged, stop, analysed, times.snapshot() - t0)
        val startGeneration = MemoryWipe.generation.get()
        if (cursor.signature() != signature) cursor.reset(signature)
        // a cursor whose row now holds another frame is stale (Delete all restarted the table, or the last row was deleted and its position reused): start over; frames already tagged are passed without running a model
        if (cursor.get() > 0 && cursor.lastId().isNotEmpty() && idAt(cursor.get()) != cursor.lastId()) cursor.reset(signature)
        while (analysed < limit) {
            val batch = frames(cursor.get(), BATCH)
            if (batch.isEmpty()) return result(Stop.DONE)
            for ((row, f) in batch) {
                // a Delete all while this run was working restarted the table: the cursor no longer means anything, start over next time
                if (com.rokid.context.provenance.ProvenanceGate.forGraph(com.rokid.context.memory.MemoryGraph.get(context)).check(emptyList<String>(), startGeneration) is com.rokid.context.provenance.ProvenanceGate.Verdict.Denied) { cursor.reset(signature); return result(Stop.DONE) }   // the gate's wipe check
                if (analysed >= limit) return result(Stop.MORE)
                if (!allowed()) return result(Stop.NOT_ALLOWED)
                if (timeUp()) return result(Stop.MORE)
                if (done(f)) { cursor.set(row); cursor.setLast(row, f.id); processed++; continue }      // nothing to do: not an analysed frame
                analysed++
                val generation = MemoryWipe.generation.get()             // BEFORE the photo is read
                try {
                    val a = if (analyse != null) analyse.invoke(f) else times.time(StageTimes.Stage.DECODE) { decode(f.path) }?.let { rgb ->
                        pipeline.analyse(rgb.bytes, rgb.w, rgb.h).also { if (it.faceIndex.isNotEmpty()) onFaces(f.id, rgb.w, rgb.h, it.faceIndex, generation) }
                    }
                    if (a != null) {
                        val (owned, generic) = a.vehicles.partition { "verdict:verified" in it.tags.split(' ') || "verdict:probable" in it.tags.split(' ') }
                        tagged += times.time(StageTimes.Stage.WRITE) {
                            DetectionTagWriter.write(context, f.id, DetectionTagWriter.SOURCE_DETECTOR, generic, generation, model = "yolox-tiny", modelVersion = "0.1.1rc0") +
                                DetectionTagWriter.write(context, f.id, DetectionTagWriter.SOURCE_PLATE, owned, generation, model = "ppocr-v3+plate-rule") +
                                DetectionTagWriter.write(context, f.id, DetectionTagWriter.SOURCE_OCR, a.text, generation, model = "ppocr-v3") +
                                DetectionTagWriter.write(context, f.id, DetectionTagWriter.SOURCE_FACE, a.people, generation, model = "yunet")
                        }
                        var namingSkipped = false
                        val deg = a.degraded == true
                        // clean names pass: a note written in degraded mode (deg:1) is re-checked with the full roster, and only those notes: kept when the same person still matches CONFIDENTLY, deleted otherwise
                        if (a.degraded == false && !recheckDegradedNotes(f.id, a)) return result(Stop.BUSY)
                        // degraded mode writes only CONFIDENT notes that carry the deg:1 token, whatever the producer handed over
                        val toName = if (deg) a.names.filter { val t = it.tag.tags.split(' '); FaceNamesPass.DEGRADED_TOKEN in t && "tier:confident" in t } else a.names
                        for ((personId, named) in toName.groupBy({ it.personId }, { it.tag })) {
                            if (!namingOn()) { namingSkipped = true; break }
                            if (a.epochs[personId]?.let { it != FaceNames.epoch(personId) } == true) { namingSkipped = true; break }     // the templates changed while this photo waited: it is matched again, never named with the old ones
                            if (!personPresent(personId)) { if (FaceNames.isRemoving(personId)) { namingSkipped = true; break } else continue }   // being removed or re-referenced: the photo is NOT passed (the same roster names it afterwards); a person missing from the roster is passed
                            if (!namingOn()) { namingSkipped = true; break }   // switched off while personPresent() was suspended
                            val source = DetectionTagWriter.faceNameSource(personId)
                            tagged += times.time(StageTimes.Stage.WRITE) { FaceNames.nameWrite { DetectionTagWriter.write(context, f.id, source, named, generation, model = "yunet+sface", gate = { personPresent(personId) && namingOn() && a.epochs[personId]?.let { it == FaceNames.epoch(personId) } != false }) } }
                            // a note written before boxes existed gets its box added IN PLACE (same row); a refused store keeps the frame for the next run
                            val box = named.firstNotNullOfOrNull { t -> t.tags.split(' ').firstOrNull { it.startsWith("box:") } }
                            if (FaceNames.isRemoving(personId)) { namingSkipped = true; break }     // marked while this photo was being written: the gate may have refused the note, so the photo is not passed
                            if (box != null && !deg && namingOn() && addBox(f.id, source, box, generation) == DetectionTagWriter.Upgrade.FAILED) return result(Stop.BUSY)
                            // removed while this photo was being written: sweep the note (Forget of the person ran before it existed)
                            if (!deg && !personPresent(personId)) named.mapNotNull { t -> t.tags.split(' ').firstOrNull { it.startsWith("person:") } }.distinct().forEach { FaceNames.sweep(context, it) }
                        }
                        // a name was skipped because naming went off: the photo is NOT passed, so the same roster names it when naming is back
                        if (namingSkipped) return result(Stop.NOT_ALLOWED)
                    }
                } catch (e: DetectionRefused) {
                    return result(when (e.reason) { DetectionRefused.Reason.BUSY -> Stop.BUSY; DetectionRefused.Reason.MODEL_MISSING -> Stop.MODELS_MISSING; else -> Stop.NOT_ALLOWED })
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Throwable) {
                    // A failure counts against THIS frame, and a frame that keeps failing is given up after [MAX_FAILURES], only when the models are known to work. Nothing about the content is logged.
                    // After a success in this run the models are proven; a FIRST-frame failure is told apart by a synthetic self-test (it fails too = model-wide: nothing is counted and the queue waits for the model).
                    val modelsWork = processed > 0 || selfTest()
                    if (!modelsWork || cursor.failed(f.id) < MAX_FAILURES) return result(Stop.FAILED)
                }
                cursor.clearFailures(f.id); cursor.set(row); cursor.setLast(row, f.id); processed++
            }
        }
        return result(if (frames(cursor.get(), 1).isEmpty()) Stop.DONE else Stop.MORE)   // the limit ended the loop: is anything really left?
    }

    /** True when every degraded-mode note of this photo was settled (nothing to do, or the wrong ones deleted); false = a deletion was refused, the photo is tried again. */
    private suspend fun recheckDegradedNotes(frameId: String, a: PhotoAnalysis): Boolean {
        val prefix = "rokid_tag_${DetectionTagWriter.SOURCE_FACE_NAME}-"
        val rows = com.rokid.context.memory.MemoryGraph.get(context).db.memoryDao().forFrames(listOf(frameId), 500)
            .filter { it.type == com.rokid.context.ai.detect.DetectionTags.PERSON && it.id.startsWith(prefix) && FaceNamesPass.DEGRADED_TOKEN in it.tags.split(' ') }
        if (rows.isEmpty()) return true
        val keep = a.names.filter { "tier:confident" in it.tag.tags.split(' ') }.map { it.personId }.toSet()
        val drop = rows.filter { it.id.removePrefix(prefix).substringBefore("_${frameId}_") !in keep }.map { it.id }
        return drop.isEmpty() || com.rokid.context.orchestration.forget.ForgetActions.forgetFactsOutcome(context, drop).committed
    }

    companion object { const val MAX_FAILURES = 3; private const val BATCH = 100 }
}
