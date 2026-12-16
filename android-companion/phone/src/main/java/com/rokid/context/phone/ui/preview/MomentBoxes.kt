package com.rokid.context.phone.ui.preview

import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.core.ui.components.BoxKind
import com.rokid.context.core.ui.components.LabelledBox
import com.rokid.context.memory.db.MemoryEntity

/** The boxes of one photo, read from its detection notes' `box:` tags. A note without a valid box (an unnamed face, an older note, a garbled tag) adds none: nothing is invented. */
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
            DetectionTags.VEHICLE -> {
                val cls = tokens.firstOrNull { it.startsWith("cls:") }?.removePrefix("cls:").orEmpty()
                val label = when {
                    "verdict:verified" in tokens -> "Your $cls"
                    "verdict:probable" in tokens -> "Possibly your $cls"
                    else -> cls
                }
                LabelledBox(f, label.trim().replaceFirstChar { it.uppercase() }, BoxKind.VEHICLE)
            }
            else -> null
        }
    }
}
