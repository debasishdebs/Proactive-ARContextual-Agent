package com.rokid.context.phone.ui.preview

import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.core.ui.components.BoxTap
import com.rokid.context.core.ui.components.BoxTapKind
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.memory.db.MemoryEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import com.rokid.context.work.frames.detect.FaceBoxesRead

/**
 * The boxes of one photo, read from its detection notes' `box:` tags. Only named faces carry a stored box in the notes: vehicles and unnamed faces (a count only) have none. [merge] adds the unnamed faces
 * from the face index (geometry only, held in memory for the open photo and never stored). A note without a valid box (an older note, a garbled tag) adds none: nothing is invented.
 */
object MomentBoxes {
    private const val SUFFIX = " is in the photo"

    /** An index face whose box overlaps a named box this much (IoU) is that named face, not another. */
    private const val SAME_FACE_IOU = 0.5f

    /** A key for a box that is the same across redraws: the photo and the box rounded to a thousandth. */
    fun faceKey(frameId: String, b: BoxFraction): String = "$frameId:" + listOf(b.x, b.y, b.w, b.h).joinToString(",") { "%.3f".format(java.util.Locale.ROOT, it) }

    /** The [named] boxes plus a dashed grey box (no label) for every index face not already drawn as a named one. Unavailable or none adds nothing (no error text). */
    fun merge(frameId: String, named: List<LabelledBox>, index: FaceBoxesRead): List<LabelledBox> {
        val faces = (index as? FaceBoxesRead.Faces)?.faces ?: return named
        val extra = faces.mapNotNull { g ->
            val f = BoxFraction(g.x, g.y, g.w, g.h)
            if (named.any { it.kind != BoxKind.VEHICLE && iou(it.box, f) >= SAME_FACE_IOU }) null
            else LabelledBox(f, UNNAMED_LABEL, BoxKind.UNNAMED, BoxTap(BoxTapKind.UNNAMED, null, null, faceKey(frameId, f)))
        }
        return named + extra
    }

    /**
     * The live boxes of one photo: re-read whenever the notes change AND whenever the face index changes ([indexChanges], at most once per window), so a Forget, Delete all, naming-off or wipe makes the unnamed boxes go even when no note
     * changed. A read in flight is never cancelled by a newer trigger (slow Room or index reads would starve under a backfill's constant signals): triggers conflate to at most one pending refresh, which re-reads the open photo after the running one finishes, so a signal is never lost. The result is for [frameId] only (the caller collects one flow per photo).
     */
    fun live(
        frameId: String, noteChanges: Flow<Unit>, indexChanges: Flow<Long>, notes: suspend () -> List<MemoryEntity>, index: suspend () -> FaceBoxesRead, debounceMs: Long = INDEX_DEBOUNCE_MS,
    ): Flow<List<LabelledBox>> = merge(noteChanges, indexChanges.conflate().transform { emit(Unit); delay(debounceMs) }).conflate().map { merge(frameId, of(frameId, notes()), index()) }.distinctUntilChanged()

    private const val INDEX_DEBOUNCE_MS = 300L

    private fun iou(a: BoxFraction, b: BoxFraction): Float {
        val w = minOf(a.x + a.w, b.x + b.w) - maxOf(a.x, b.x); val h = minOf(a.y + a.h, b.y + b.h) - maxOf(a.y, b.y)
        if (w <= 0f || h <= 0f) return 0f
        val inter = w * h
        return inter / (a.w * a.h + b.w * b.h - inter)
    }

    /** An unnamed face shows no name on its box (the people strip says "Add name"). */
    const val UNNAMED_LABEL = ""

    fun of(frameId: String, notes: List<MemoryEntity>): List<LabelledBox> = notes.mapNotNull { n ->
        val box = NormBox.parse(n.tags) ?: return@mapNotNull null
        val tokens = n.tags.split(' ')
        // clamp so a stored box never reaches past the photo
        val x = box.x.coerceIn(0f, 1f); val y = box.y.coerceIn(0f, 1f)
        val f = BoxFraction(x, y, box.w.coerceAtMost(1f - x), box.h.coerceAtMost(1f - y))
        if (f.w <= 0f || f.h <= 0f) return@mapNotNull null
        when (n.type) {
            DetectionTags.PERSON -> {
                if (tokens.none { it.startsWith("person:") }) return@mapNotNull null
                val possible = "tier:possible" in tokens
                val person = tokens.first { it.startsWith("person:") }.removePrefix("person:")
                LabelledBox(f, n.text.removeSuffix(SUFFIX), if (possible) BoxKind.POSSIBLE else BoxKind.CONFIDENT, BoxTap(BoxTapKind.NAMED, person, n.id, faceKey(frameId, f)))
            }
            else -> null
        }
    }
}
