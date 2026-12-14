package com.rokid.context.core.ui.components

import kotlin.math.max
import kotlin.math.min

/** A box as fractions (0..1) of a photo's width and height (a detected face): independent of the pixels the photo is shown at. */
data class BoxFraction(val x: Float, val y: Float, val w: Float, val h: Float)

/** A rectangle in view pixels. */
data class PxRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
}

/** How a photo fills its view: [FIT] shows all of it (letterboxed), [CROP] fills the view and cuts the overflow (`ContentScale.Fit` and `ContentScale.Crop`, both centred). */
enum class FitMode { FIT, CROP }

/** Where a [BoxFraction] of a photo lands on screen. Pure, so it is unit-tested; the drawing only strokes the rectangle. */
object BoxOverlay {
    /** The box in view pixels for a photo of [imgW] x [imgH] shown in a view of [viewW] x [viewH] by [mode], clipped to the view (a box cut away by [FitMode.CROP] is clipped or null when none of it shows). */
    fun rect(box: BoxFraction, imgW: Int, imgH: Int, viewW: Float, viewH: Float, mode: FitMode): PxRect? {
        if (imgW <= 0 || imgH <= 0 || viewW <= 0f || viewH <= 0f) return null
        val scale = if (mode == FitMode.FIT) min(viewW / imgW, viewH / imgH) else max(viewW / imgW, viewH / imgH)
        val dx = (viewW - imgW * scale) / 2f; val dy = (viewH - imgH * scale) / 2f
        val l = dx + box.x * imgW * scale; val t = dy + box.y * imgH * scale
        val r = dx + (box.x + box.w) * imgW * scale; val b = dy + (box.y + box.h) * imgH * scale
        val out = PxRect(l.coerceIn(0f, viewW), t.coerceIn(0f, viewH), r.coerceIn(0f, viewW), b.coerceIn(0f, viewH))
        return if (out.width > 0f && out.height > 0f) out else null
    }
}
