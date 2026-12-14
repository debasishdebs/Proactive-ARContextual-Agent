package com.rokid.context.phone.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rokid.context.work.frames.detect.DetectionProgress
import com.rokid.context.work.frames.detect.ModelLine
import java.util.Locale

/** The words of a detector's progress line ("N of M photos analysed"); pure, so a JVM test pins them. Counts only, never a name or a value. */
object ScanProgressModel {
    const val NOT_DOWNLOADED = "not downloaded"
    const val NO_PHOTOS = "no photos yet"
    const val PAUSED = "paused: on-device models are off"

    private fun n(v: Int) = String.format(Locale.US, "%,d", v)

    /** "Faces: 1,234 of 23,013 photos analysed · 87 found" / "Faces: not downloaded". */
    fun line(label: String, p: DetectionProgress, m: ModelLine, found: String = "found"): String = when {
        !m.ready -> "$label: $NOT_DOWNLOADED"
        p.total <= 0 -> "$label: $NO_PHOTOS"
        else -> "$label: ${n(minOf(p.analysed, p.total))} of ${n(p.total)} photos analysed" + (if (m.tags > 0) " · ${n(m.tags)} $found" else "") + (if (!p.enabled) " ($PAUSED)" else "")
    }

    /** 0..1 for the bar, or null when there is no bar (model missing, or no photos). */
    fun fraction(p: DetectionProgress, m: ModelLine): Float? = if (!m.ready || p.total <= 0) null else (p.analysed.toFloat() / p.total).coerceIn(0f, 1f)
}

/** One model's progress: its line and, when the model is on the phone, a bar. [tag] names the row for tests. */
@Composable
fun ScanProgressRow(label: String, progress: DetectionProgress?, line: ModelLine, tag: String, found: String = "found") {
    if (progress == null) return
    Column(Modifier.fillMaxWidth()) {
        NoticeText(ScanProgressModel.line(label, progress, line, found), tag = "${tag}_text")
        ScanProgressModel.fraction(progress, line)?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth().testTag("${tag}_bar")) }
    }
}
