package com.rokid.context.work.frames.detect

/**
 * One worker invocation's drain of the detection backlog: [runOnce] (a small batch, so the cursor and the heat checks stay fine-grained) is repeated while it reports [DetectionRunner.Stop.MORE], the time budget
 * [budgetMs] (WorkManager ends a run at about 10 minutes) is not used up and the worker is not [stopped]. Every gate (switch, battery, thermal, power saver, model budget) is asked by the runner before each photo, so a
 * closed gate ends the loop at once with its own stop reason. Pure: the clock and the batch are injected.
 */
class DetectionDrain(
    private val runOnce: suspend (limit: Int) -> DetectionRunner.Result,
    private val now: () -> Long,
    private val budgetMs: Long = BUDGET_MS,
    private val batch: Int = BATCH,
    private val stopped: () -> Boolean = { false },
) {
    /** [last] is the stop reason of the final batch; [timeUp] says the loop ended because the budget was used (or the worker was stopped) while frames remained. */
    class Outcome(val processed: Int, val tagged: Int, val batches: Int, val last: DetectionRunner.Stop, val timeUp: Boolean, val analysed: Int = 0, val times: StageTimes.Snapshot = StageTimes.Snapshot())

    /** What the worker does next. */
    enum class Next { FINISHED, CHAIN, RETRY }

    suspend fun drain(): Outcome {
        val start = now(); var processed = 0; var tagged = 0; var batches = 0; var analysed = 0; var times = StageTimes.Snapshot()
        var r: DetectionRunner.Result
        while (true) {
            r = runOnce(batch); batches++; processed += r.processed; tagged += r.tagged; analysed += r.analysed; times += r.times
            if (r.stop != DetectionRunner.Stop.MORE) return Outcome(processed, tagged, batches, r.stop, timeUp = false, analysed, times)
            if (stopped() || now() - start >= budgetMs) return Outcome(processed, tagged, batches, r.stop, timeUp = true, analysed, times)
        }
    }

    companion object {
        /** A closed gate (power, heat, a person being changed) ended the drain. */
        fun recheck(o: Outcome?): Boolean = o?.last == DetectionRunner.Stop.NOT_ALLOWED

        /** Why a run was refused. Only [HEAT] (the phone cools in minutes) and [PERSON_CHANGING] (a sweep is running) get a short re-check; battery saver, the battery limit and the master switch wait for the 15-minute periodic request (battery first). */
        enum class Refusal { HEAT, POWER_SAVER, BATTERY_LIMIT, OFF, PERSON_CHANGING }

        /** The first closed gate, in the order the worker asks: master switch, heat, battery saver, the user's battery limit while unplugged ([limitPct] 0 = none). Null = the work may run. */
        fun refusal(enabled: Boolean, heatOk: Boolean, powerSave: Boolean, batteryPct: Int, limitPct: Int, charging: Boolean): Refusal? = when {
            !enabled -> Refusal.OFF
            !heatOk -> Refusal.HEAT
            powerSave -> Refusal.POWER_SAVER
            limitPct > 0 && batteryPct in 0..limitPct && !charging -> Refusal.BATTERY_LIMIT
            else -> null
        }

        /** The most of the names pass's budget that sweep retries and index pruning may use before photo analysis starts. */
        fun housekeepingShareMs(budgetMs: Long): Long = (budgetMs / 4).coerceAtLeast(0L)

        /** The first step of the re-check backoff, in minutes. */
        const val RECHECK_DELAY_MIN = 3L
        private val BACKOFF_MIN = listOf(RECHECK_DELAY_MIN, 6L, 12L, 15L)

        /** Minutes before the next re-check: 3, 6, 12, then 15 while the gate stays closed ([stillClosed] counts earlier closed re-checks without progress); null = no re-check. */
        fun recheckDelayMin(refusal: Refusal?, stillClosed: Int): Long? = if (refusal == Refusal.HEAT || refusal == Refusal.PERSON_CHANGING) BACKOFF_MIN[stillClosed.coerceIn(0, BACKOFF_MIN.size - 1)] else null

        /** The count kept for the next run: back to 0 when the run made progress or no re-check is wanted, else one more closed re-check. */
        fun nextStillClosed(previous: Int, progress: Boolean, wanted: Boolean): Int = if (progress || !wanted) 0 else previous + 1

        /** About 8 of WorkManager's 10 minutes. */
        const val BUDGET_MS = 8 * 60_000L
        const val BATCH = 8

        /**
         * MORE (the budget ran out with photos left) chains an immediate follow-up; DONE, a closed gate, missing models or a switched-off master end here (the periodic request, every 15 minutes, is the safety net that
         * resumes after a heat or battery pause); BUSY and FAILED ask WorkManager for a backed-off retry.
         */
        fun next(o: Outcome): Next = when (o.last) {
            DetectionRunner.Stop.MORE -> Next.CHAIN
            DetectionRunner.Stop.BUSY, DetectionRunner.Stop.FAILED -> Next.RETRY
            DetectionRunner.Stop.DONE, DetectionRunner.Stop.NOT_ALLOWED, DetectionRunner.Stop.MODELS_MISSING -> Next.FINISHED
        }
    }
}
