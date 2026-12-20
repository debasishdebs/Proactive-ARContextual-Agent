package com.rokid.context.core.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokid.context.core.ui.theme.PcColors

/** What a box marks: a confident named face is solid mint, a possible one dashed white (hedged like its note), a vehicle amber, a face without a name dashed grey. */
enum class BoxKind { CONFIDENT, POSSIBLE, VEHICLE, UNNAMED }

/** Whether a tapped face box is a named person's or an unnamed face. */
enum class BoxTapKind { NAMED, UNNAMED }

/** What a tap on a box reports: [personId] (the person's tag id) and [noteId] only for a named face, and a [faceKey] (frame id and the rounded box) that is stable for the same box across redraws. Never a fingerprint. */
data class BoxTap(val kind: BoxTapKind, val personId: String?, val noteId: String?, val faceKey: String)

/** One box on a photo with the short [label] shown at its corner (the name or vehicle kind from the note, which is already owner-visible text). [tap] is what a tap on it reports (null: not tappable). */
data class LabelledBox(val box: BoxFraction, val label: String, val kind: BoxKind, val tap: BoxTap? = null)

/** Draws [boxes] over a photo of [imgW] x [imgH] shown with [FitMode.FIT] in this layer's own size (fill the same area as the image). Invalid or fully clipped boxes draw nothing. [onBoxTap] (null: no-op, boxes take no touches) hears a tap on a box that has a [LabelledBox.tap]; the box whose face key is [highlightKey] is drawn heavier. A label sits above its box (inside the photo's top edge when there is no room). */
@Composable
fun FrameBoxLayer(boxes: List<LabelledBox>, imgW: Int, imgH: Int, modifier: Modifier = Modifier, onBoxTap: ((BoxTap) -> Unit)? = null, highlightKey: String? = null) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }; val hPx = with(density) { maxHeight.toPx() }
        boxes.forEach { b ->
            val r = BoxOverlay.rect(b.box, imgW, imgH, wPx, hPx, FitMode.FIT) ?: return@forEach
            val color = when (b.kind) { BoxKind.CONFIDENT -> PcColors.Mint; BoxKind.POSSIBLE -> Color.White; BoxKind.VEHICLE -> PcColors.ChipAmber.second; BoxKind.UNNAMED -> Color.LightGray }
            val dash = if (b.kind == BoxKind.POSSIBLE || b.kind == BoxKind.UNNAMED) PathEffect.dashPathEffect(floatArrayOf(18f, 12f)) else null
            Box(
                Modifier.offset { androidx.compose.ui.unit.IntOffset(r.left.toInt(), r.top.toInt()) }
                    .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                    .drawBehind {
                        val s = Size(size.width, size.height)
                        val heavy = if (highlightKey != null && b.tap?.faceKey == highlightKey) 2f else 1f
                        if (dash == null) drawRect(Color.White, size = s, style = Stroke(3.dp.toPx() * heavy))   // a white edge keeps a solid box visible on any photo
                        drawRect(color, size = s, style = Stroke(1.5.dp.toPx() * heavy, pathEffect = dash))
                    }
                    .testTag("frame_box"),
            ) {
                // the touch target is a child, so the label stays a node of its own
                val tap = b.tap
                if (onBoxTap != null && tap != null) Box(Modifier.fillMaxSize().clickable { onBoxTap(tap) })
                if (b.label.isNotBlank()) Text(
                    b.label, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .layout { m, c ->
                            val p = m.measure(c.copy(minWidth = 0, minHeight = 0, maxWidth = (wPx - r.left).toInt().coerceAtLeast(0), maxHeight = Constraints.Infinity))
                            layout(p.width, p.height) { p.place(0, if (r.top >= p.height) -p.height else 0) }
                        }
                        .background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 4.dp, vertical = 1.dp).testTag("frame_box_label"),
                )
            }
        }
    }
}
