package com.rokid.context.work.frames.detect

import com.rokid.context.ai.budget.ModelBudgets
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One model to measure: [run] performs one inference on a synthetic photo; it throws when the model cannot run. */
class Probe(val name: String, val ready: () -> Boolean, val run: suspend () -> Unit)

/** The measurement of one model (v1.7.2): speed cold and warm, and the app's memory before, at its peak and after the model unloaded. Counts and numbers only. */
class SelfTestLine(val name: String, val outcome: Outcome, val coldMs: Long = 0, val warmMs: Long = 0, val pssBeforeMb: Int = 0, val pssPeakMb: Int = 0, val pssAfterMb: Int = 0) {
    enum class Outcome { OK, NOT_DOWNLOADED, SWITCH_OFF, FAILED }
    /** The line the screen shows, e.g. `Vehicles: cold 820 ms, warm 95 ms, memory 640 -> 790 MB (peak), 655 MB after unload`. */
    fun text(): String = when (outcome) {
        Outcome.OK -> "$name: cold $coldMs ms, warm $warmMs ms, memory $pssBeforeMb -> $pssPeakMb MB at peak, $pssAfterMb MB after unload (limit ${LIMIT_MB} MB)"
        Outcome.NOT_DOWNLOADED -> "$name: not downloaded"
        Outcome.SWITCH_OFF -> "$name: \"Use on-device models\" is off"
        Outcome.FAILED -> "$name: could not run"
    }
    companion object { const val LIMIT_MB = 1_500 }
}

/**
 * Measures each model on this phone (v1.7.2: the RAM band and the latency acceptance of the plan). For every model that is downloaded and allowed: memory before, one cold run (loads the model), memory at the peak, one warm run,
 * then the budget unloads everything and memory is read again. [pssMb] and [now] are injected so the arithmetic is tested; the app passes the process PSS and the monotonic clock. The runs use the real engines (under the switch,
 * the lease and the budget): a model that cannot run is FAILED, never a crash. Nothing here logs or returns a photo, text or name.
 */
class ModelSelfTest(private val allowed: () -> Boolean, private val pssMb: () -> Int, private val now: () -> Long, private val unloadAll: suspend () -> Unit = { ModelBudgets.shared.trim() }) {
    suspend fun run(probes: List<Probe>): List<SelfTestLine> = probes.map { measured(it) }

    private suspend fun measured(p: Probe): SelfTestLine {
        if (!allowed()) return SelfTestLine(p.name, SelfTestLine.Outcome.SWITCH_OFF)
        if (!p.ready()) return SelfTestLine(p.name, SelfTestLine.Outcome.NOT_DOWNLOADED)
        var line = SelfTestLine(p.name, SelfTestLine.Outcome.FAILED)
        try {
            unloadAll(); val before = pssMb()
            val t0 = now(); p.run(); val cold = now() - t0
            val peak = pssMb()
            val t1 = now(); p.run(); val warm = now() - t1
            line = SelfTestLine(p.name, SelfTestLine.Outcome.OK, cold, warm, before, maxOf(peak, pssMb()), 0)   // the peak is the highest of the samples after the cold AND the warm run
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Throwable) { /* stays FAILED */ }
        finally { withContext(NonCancellable) { runCatching { unloadAll() } } }   // the model never stays resident after its test: on success, failure or the screen being left
        // the memory after THIS model's unload, read before the next probe runs
        return if (line.outcome == SelfTestLine.Outcome.OK) SelfTestLine(line.name, line.outcome, line.coldMs, line.warmMs, line.pssBeforeMb, line.pssPeakMb, pssMb()) else line
    }

    /** What the owner can act on: nothing measured is said plainly (never a pass), and a model that pushes the peak over the limit is named. */
    fun verdict(lines: List<SelfTestLine>): String {
        if (lines.none { it.outcome == SelfTestLine.Outcome.OK }) return "Nothing was measured: turn on \"Use on-device models\" and download at least one model."
        val failed = lines.filter { it.outcome == SelfTestLine.Outcome.FAILED }.map { it.name }
        val over = lines.filter { it.outcome == SelfTestLine.Outcome.OK && it.pssPeakMb > SelfTestLine.LIMIT_MB }.map { it.name }
        val tail = if (failed.isEmpty()) "" else " Could not run: ${failed.joinToString()} (not measured)."
        return (if (over.isEmpty()) "Measured models are within the ${SelfTestLine.LIMIT_MB} MB limit." else "Over the ${SelfTestLine.LIMIT_MB} MB limit at peak: ${over.joinToString()}.") + tail
    }

    companion object {
        /** The probes of the real engines on a synthetic grey 480x640 photo. */
        fun probes(context: android.content.Context): List<Probe> {
            val rgb = ByteArray(480 * 640 * 3) { 128.toByte() }
            return listOf(
                Probe("Vehicles", { DetectionEngines.vehicleReady(context) }) { DetectionEngines.vehicle(context).detect(rgb, 480, 640) },
                Probe("Text", { DetectionEngines.ocrReady(context) }) { DetectionEngines.ocr(context).read(rgb, 480, 640) },
                Probe("Faces", { DetectionEngines.faceReady(context) }) { DetectionEngines.face(context).faces(rgb, 480, 640) },
            )
        }
    }
}
