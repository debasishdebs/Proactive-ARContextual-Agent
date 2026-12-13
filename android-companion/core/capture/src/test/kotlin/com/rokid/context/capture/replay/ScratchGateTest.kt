package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): tally of Gate outcomes/reasons per trace dir list (env PCA_SCRATCH_TRACES, ':'-separated). */
class ScratchGateTest {
    @Test fun run() {
        val ds = (System.getenv("PCA_SCRATCH_TRACES") ?: "").split(":").filter { it.isNotBlank() }
        if (ds.isEmpty()) return
        val tally = HashMap<String, Int>(); var mins = 0.0
        for (d in ds) {
            val dir = File(d)
            val (manifest, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
            mins += (manifest.endElapsedMs - manifest.startElapsedMs) / 60000.0
            for (i in 0 until manifest.chunkCount) for (e in ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events) {
                if (e is TraceEvent.Gate) tally.merge("${e.outcome}/${e.reason}", 1, Int::plus)
            }
        }
        val tot = tally.values.sum()
        println("GT minutes=${"%.0f".format(mins)} gateEvents=$tot (${"%.2f".format(tot / mins)}/min)")
        for ((k, v) in tally.entries.sortedByDescending { it.value }.take(14)) println("GT $k = $v (${"%.0f".format(100.0 * v / tot)}%)")
    }
}
