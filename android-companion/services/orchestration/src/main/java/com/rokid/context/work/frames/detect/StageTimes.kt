package com.rokid.context.work.frames.detect

/**
 * Milliseconds spent in each stage of the detection work (v1.20): the sum over the photos of a run, so the log can say where the time goes without saying anything about a photo. Counts and milliseconds only.
 * The clock is injected (tests use a fake one); production reads the monotonic clock.
 */
class StageTimes(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) {
    enum class Stage { DECODE, VEHICLE, PLATE, OCR, FACE, MATCH, WRITE }

    private val ms = LongArray(Stage.values().size)

    /** Runs [block] and adds its elapsed time to [stage] (also when it throws). */
    suspend fun <T> time(stage: Stage, block: suspend () -> T): T {
        val start = clock()
        try { return block() } finally { synchronized(ms) { ms[stage.ordinal] += clock() - start } }
    }

    fun snapshot(): Snapshot = synchronized(ms) { Snapshot(ms.copyOf()) }

    class Snapshot(private val ms: LongArray = LongArray(Stage.values().size)) {
        operator fun get(s: Stage): Long = ms[s.ordinal]
        operator fun plus(o: Snapshot) = Snapshot(LongArray(ms.size) { ms[it] + o.ms[it] })
        operator fun minus(o: Snapshot) = Snapshot(LongArray(ms.size) { ms[it] - o.ms[it] })

        /** The log words: numbers only. */
        fun logText(): String = "decodeMs=${this[Stage.DECODE]} vehMs=${this[Stage.VEHICLE]} plateMs=${this[Stage.PLATE]} ocrMs=${this[Stage.OCR]} faceMs=${this[Stage.FACE]} matchMs=${this[Stage.MATCH]} writeMs=${this[Stage.WRITE]}"
    }
}
