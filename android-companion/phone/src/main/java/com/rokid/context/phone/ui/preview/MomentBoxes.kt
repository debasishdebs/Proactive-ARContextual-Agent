package com.rokid.context.phone.ui.preview

import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.memory.db.MemoryEntity

/**
 * The boxes of one photo, read from its detection notes' `box:` tags. Only named faces carry a stored box today: vehicles and unnamed faces (a count only) have none, so they draw nothing.
 * A note without a valid box (an older note, a garbled tag) adds none: nothing is invented.
 */
object MomentBoxes {
    private const val SUFFIX = " is in the photo"

    fun of(notes: List<MemoryEntity>): List<LabelledBox> = notes.mapNotNull { n ->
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
                LabelledBox(f, n.text.removeSuffix(SUFFIX), if (possible) BoxKind.POSSIBLE else BoxKind.CONFIDENT)
            }
            else -> null
        }
    }
}
