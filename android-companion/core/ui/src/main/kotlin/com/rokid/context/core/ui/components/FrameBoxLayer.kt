package com.rokid.context.core.ui.components

import androidx.compose.foundation.background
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rokid.context.core.ui.theme.PcColors

/** What a box marks: a confident named face is solid mint, a possible one dashed white (hedged like its note), a vehicle amber. */
enum class BoxKind { CONFIDENT, POSSIBLE, VEHICLE }

/** One box on a photo with the short [label] shown at its corner (the name or vehicle kind from the note, which is already owner-visible text). */
data class LabelledBox(val box: BoxFraction, val label: String, val kind: BoxKind)

/** Draws [boxes] over a photo of [imgW] x [imgH] shown with [FitMode.FIT] in this layer's own size (fill the same area as the image). Invalid or fully clipped boxes draw nothing. */
@Composable
fun FrameBoxLayer(boxes: List<LabelledBox>, imgW: Int, imgH: Int, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val wPx = with(density) { maxWidth.toPx() }; val hPx = with(density) { maxHeight.toPx() }
        boxes.forEach { b ->
            val r = BoxOverlay.rect(b.box, imgW, imgH, wPx, hPx, FitMode.FIT) ?: return@forEach
            val color = when (b.kind) { BoxKind.CONFIDENT -> PcColors.Mint; BoxKind.POSSIBLE -> Color.White; BoxKind.VEHICLE -> PcColors.ChipAmber.second }
            val dash = if (b.kind == BoxKind.POSSIBLE) PathEffect.dashPathEffect(floatArrayOf(18f, 12f)) else null
            Box(
                Modifier.offset { androidx.compose.ui.unit.IntOffset(r.left.toInt(), r.top.toInt()) }
                    .size(with(density) { r.width.toDp() }, with(density) { r.height.toDp() })
                    .drawBehind {
                        val s = Size(size.width, size.height)
                        if (dash == null) drawRect(Color.White, size = s, style = Stroke(3.dp.toPx()))   // a white edge keeps a solid box visible on any photo
                        drawRect(color, size = s, style = Stroke(1.5.dp.toPx(), pathEffect = dash))
                    }
                    .testTag("frame_box"),
            ) {
                if (b.label.isNotBlank()) Text(
                    b.label, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 4.dp, vertical = 1.dp).testTag("frame_box_label"),
                )
            }
        }
    }
}
