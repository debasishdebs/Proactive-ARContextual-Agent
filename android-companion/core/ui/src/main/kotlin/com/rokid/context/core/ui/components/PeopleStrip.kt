package com.rokid.context.core.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** The square of the photo, in photo pixels, that a face thumbnail shows. */
data class FaceCropRect(val left: Int, val top: Int, val size: Int)

/** The people strip's model and crop maths (pure, so they are unit-tested). The strip and the boxes read the SAME list. */
object PeopleStrip {
    /** The thumbnails around a face box: its larger side plus this fraction on every side. */
    const val MARGIN = 0.25f
    const val ADD_NAME = "Add name"
    const val UNNAMED = "Unnamed"

    /** The faces of [boxes] for the strip (vehicles are not people): named ones first, then unnamed, each group from left to right by the box's x. */
    fun faces(boxes: List<LabelledBox>): List<LabelledBox> {
        val faces = boxes.filter { it.kind != BoxKind.VEHICLE }
        return faces.filter { it.kind != BoxKind.UNNAMED }.sortedBy { it.box.x } + faces.filter { it.kind == BoxKind.UNNAMED }.sortedBy { it.box.x }
    }

    /** What is written under a thumbnail: the note's own label (the name, or "Possibly Name") for a named face, "Add name" for an unnamed one when a naming action is wired ([actionsAvailable]), else "Unnamed". */
    fun caption(b: LabelledBox, actionsAvailable: Boolean = false): String = if (b.kind == BoxKind.UNNAMED) (if (actionsAvailable) ADD_NAME else UNNAMED) else b.label

    /** The "+" badge invites a tap that names the face, so it shows only when that action is wired. */
    fun showsBadge(b: LabelledBox, actionsAvailable: Boolean): Boolean = actionsAvailable && b.kind == BoxKind.UNNAMED

    /** The square crop of a [imgW] x [imgH] photo around [box]: centred on the face, its larger side plus [margin] each way, never larger than the photo's short side, shifted (not squashed) to stay inside. Null for an empty photo or box. */
    fun crop(box: BoxFraction, imgW: Int, imgH: Int, margin: Float = MARGIN): FaceCropRect? {
        if (imgW <= 0 || imgH <= 0 || box.w <= 0f || box.h <= 0f) return null
        val cx = (box.x + box.w / 2f) * imgW; val cy = (box.y + box.h / 2f) * imgH
        val side = min(max(box.w * imgW, box.h * imgH) * (1f + 2f * margin), min(imgW, imgH).toFloat()).roundToInt().coerceAtLeast(1)
        val left = (cx - side / 2f).roundToInt().coerceIn(0, imgW - side); val top = (cy - side / 2f).roundToInt().coerceIn(0, imgH - side)
        return FaceCropRect(left, top, side)
    }
}

/**
 * The "People" strip under or over the photo: one round thumbnail per face, cut from the already decoded [photo] on the fly (nothing is decoded again or kept), named faces with their name, unnamed ones "Unnamed" (with "Add name" and a "+" badge once [actionsAvailable], i.e. a naming action is wired). A tap on a thumbnail reports the same [BoxTap] as a tap on its box; the thumbnail of [highlightKey] gets a ring.
 */
@Composable
fun PeopleStripRow(photo: ImageBitmap, boxes: List<LabelledBox>, onTap: ((BoxTap) -> Unit)?, highlightKey: String?, modifier: Modifier = Modifier, actionsAvailable: Boolean = false) {
    val faces = PeopleStrip.faces(boxes)
    if (faces.isEmpty()) return
    LazyRow(modifier.testTag("people_strip"), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(faces) { f ->     // no key: two boxes can round to the same face key
            val tap = f.tap
            val ring = tap != null && tap.faceKey == highlightKey
            Column(
                Modifier.width(64.dp).then(if (tap != null) Modifier.clickable { onTap?.invoke(tap) } else Modifier).testTag("person_thumb"),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.size(52.dp)) {
                    val crop = PeopleStrip.crop(f.box, photo.width, photo.height)
                    Canvas(Modifier.size(52.dp).clip(CircleShape).background(Color.DarkGray).border(if (ring) 2.dp else 0.dp, if (ring) Color.White else Color.Transparent, CircleShape)) {
                        if (crop != null) drawImage(photo, IntOffset(crop.left, crop.top), IntSize(crop.size, crop.size), dstSize = IntSize(size.width.toInt(), size.height.toInt()))
                    }
                    if (PeopleStrip.showsBadge(f, actionsAvailable)) Text(
                        "+", color = Color.Black, fontSize = 12.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.BottomEnd).size(18.dp).background(Color.White, CircleShape).testTag("person_add_badge"),
                    )
                }
                Text(PeopleStrip.caption(f, actionsAvailable), color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp).testTag("person_thumb_label"))
            }
        }
    }
}
