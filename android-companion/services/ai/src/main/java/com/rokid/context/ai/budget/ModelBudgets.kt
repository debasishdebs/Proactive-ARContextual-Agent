package com.rokid.context.ai.budget

/**
 * The process-wide model budget (design 2026-12-13 Revision 1 to 3): hard ceiling 1.5 GB, idle models unloaded after a minute, every heavy model leased for its native work. The estimates come from the
 * model catalog (`ramEstimateMb`) until the phone measurements replace them (plan Task 3 step 6). The retrieval embedders keep their own idle unload and are NOT leased here yet (they are light and not
 * behind the master switch); the app's memory-pressure callback also trims them.
 */
object ModelBudgets {
    const val CEILING_BYTES = 1_500_000_000L
    const val IDLE_MS = 60_000L
    val shared = ModelBudget(System::currentTimeMillis, IDLE_MS, CEILING_BYTES)

    /** A model described by a name, a weight class, an estimate and what unloading it does. */
    class Named(override val name: String, override val heavy: Boolean, override val estimatedBytes: Long, override val idleMs: Long? = null, private val unloadFn: suspend () -> Unit = {}) : BudgetedModel {
        override suspend fun unload() = unloadFn()
    }

    /** llama.cpp text generation: its handle lives only for one call, so unloading is a no-op; it still never runs beside another heavy model. Estimate to be measured. */
    val generation = Named("llama-generation", heavy = true, estimatedBytes = 900_000_000L)
}
