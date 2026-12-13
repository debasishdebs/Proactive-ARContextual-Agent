package com.rokid.context.capture.replay

import com.rokid.context.capture.trace.ChunkCodec
import com.rokid.context.capture.trace.GateOutcome
import com.rokid.context.capture.trace.TraceEvent
import com.rokid.context.capture.trace.TraceFiles
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/** SCRATCH (untracked): BASELINE vs CANDIDATE backoff on a real trace. Env PCA_SCRATCH_TRACE=<dir>, optional PCA_SCRATCH_HOURS=<first N hours>. */
class ScratchBackoffExperimentTest {
    @Test fun run() {
        val d = System.getenv("PCA_SCRATCH_TRACE") ?: ""
        assumeTrue(d.isNotBlank())
        val maxH = System.getenv("PCA_SCRATCH_HOURS")?.toDoubleOrNull()
        val dir = File(d)
        val (manifest, _) = TraceFiles.verify(dir.list()!!.toSet()) { File(dir, it).readText() }.getOrThrow()
        val raw = { (0 until manifest.chunkCount).asSequence().flatMap { i -> ChunkCodec.decode(TraceFiles.decodeFile(File(dir, TraceFiles.chunkFile(i)).readText()).getOrThrow()).getOrThrow().events.asSequence() } }
        val t0 = manifest.startElapsedMs
        val limit = maxH?.let { t0 + (it * 3_600_000).toLong() }
        val cut = manifest.endElapsedMs.let { if (limit != null) minOf(it, limit) else it }
        val ctxCounts = HashMap<String, Int>()
        raw().forEach { if (it is TraceEvent.Ctx) ctxCounts.merge(it.state.name, 1, Int::plus) }
        val wallH = java.time.Instant.ofEpochMilli(manifest.startWallMs).atZone(java.time.ZoneId.systemDefault()).hour
        val hrs = (cut - t0) / 3_600_000.0
        println("EXP ${manifest.traceId.take(8)} startLocalHour=$wallH (${if (wallH < 12) "morning" else "afternoon/evening"}) hoursReplayed=${"%.2f".format(hrs)} totalHours=${"%.2f".format((manifest.endElapsedMs - t0) / 3.6e6)} ctxEvents=$ctxCounts")
        fun ev(forceRest: Boolean) = {
            raw().let { s -> if (limit != null) s.takeWhile { it.tMs <= limit } else s }
                .map { if (forceRest && it is TraceEvent.Ctx) it.copy(state = com.rokid.context.core.model.context.ContextState.REST) else it }
        }
        val runs = listOf(
            "BASELINE" to { CaptureSimulator.replay(ev(false)(), manifest, ReplayCandidate("b", mode = ReplayMode.BASELINE)) },
            "CAND_recordedCtx" to { CaptureSimulator.replay(ev(false)(), manifest, ReplayCandidate("c", mode = ReplayMode.CANDIDATE)) },
            "CAND_forcedREST" to { CaptureSimulator.replay(ev(true)(), manifest, ReplayCandidate("c", mode = ReplayMode.CANDIDATE)) },
        )
        for ((name, f) in runs) {
            val r = f()
            val nH = Math.ceil(hrs).toInt().coerceAtLeast(1)
            val opens = IntArray(nH); val keeps = IntArray(nH)
            r.opens.forEach { val h = ((it.atMs - t0) / 3_600_000L).toInt(); if (h in 0 until nH) opens[h]++ }
            r.gates.filter { it.outcome == GateOutcome.KEEP }.forEach { val h = ((it.tMs - t0) / 3_600_000L).toInt(); if (h in 0 until nH) keeps[h]++ }
            val b = r.backoff
            println("EXP ${manifest.traceId.take(8)} $name opens=${r.opens.size} opens/h=${"%.1f".format(r.opens.size / hrs)} keeps(gates)=${r.keeps} keeps/h=${"%.1f".format(r.keeps / hrs)} skips=${r.skips} recordedOpens=${r.recordedOpens.size} admittedKeeps=${b.admittedKeeps} admittedSkips=${b.admittedSkips} candOnlyOpens=${b.candidateOnlyOpens} suppressedScores=${b.suppressedScores} forcedOpens=${b.forcedOpens} grows=${b.grows} imuGrows=${b.imuGrows} finalStep=${b.finalStep} resets=${b.resets.format()} stepsRepro=${b.stepsReproduced} stepsMismatch=${b.stepsMismatched} inexact=${r.inexact} pass=${r.passed} fail=${r.failed}")
            println("EXP ${manifest.traceId.take(8)} $name perHour opens=${opens.toList()} keeps=${keeps.toList()}")
        }
    }
}
