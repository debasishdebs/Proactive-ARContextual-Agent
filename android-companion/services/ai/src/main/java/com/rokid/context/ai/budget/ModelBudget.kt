package com.rokid.context.ai.budget

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** One on-device model the budget can unload. [unload] returns only after the memory is released and must be safe to call when nothing is loaded. */
interface BudgetedModel {
    val name: String
    /** A heavy model (a captioner, a generator, a detector) never runs beside another heavy model. Light models (small embedders) are budgeted by bytes only. */
    val heavy: Boolean
    /** What the model is expected to add to the process while loaded, measured on the phone (design Revision 1). */
    val estimatedBytes: Long
    /** How long this model may sit idle before the idle sweep unloads it; null = the budget's default. A model kept for continuous work (an embedder while capture runs) asks for minutes, not seconds. */
    val idleMs: Long? get() = null
    suspend fun unload()
}

class BudgetRefused(message: String) : Exception(message)

/**
 * The shared model budget (design 2026-12-13 Revision 1 to 3): hard ceiling [ceilingBytes] (1.5 GB), at most one heavy model resident or running, idle models unloaded after [idleMs] and on memory pressure.
 * A lease spans the actual native work: a leased model is never unloaded and a competing heavy model waits for the lease to end (up to [waitTimeoutMs], then [BudgetRefused]). Lock order: this budget's
 * state lock first, then a model's own lock inside [BudgetedModel.unload]; the state lock is NOT held while a model runs, and a model never holds its own lock while waiting in [lease].
 */
class ModelBudget(
    private val now: () -> Long,
    private val idleMs: Long,
    private val ceilingBytes: Long,
    private val waitTimeoutMs: Long = 10_000,
) {
    private class Entry(val model: BudgetedModel) { var resident = false; var leases = 0; var lastUsedMs = 0L; var unloadWhenIdle = false }

    private val lock = Mutex()
    private val entries = LinkedHashMap<String, Entry>()
    private var changed = CompletableDeferred<Unit>()

    fun register(model: BudgetedModel) { entries.getOrPut(model.name) { Entry(model) } }

    /**
     * Runs [block] holding a lease on [model]; admits it first (unloading idle models, waiting for a competing heavy lease). [check] runs under the state lock at every admission attempt BEFORE anything is evicted or reserved
     * (it throws to refuse): a request whose model was retired while it waited evicts nothing and reserves nothing.
     */
    suspend fun <T> lease(model: BudgetedModel, check: () -> Unit = {}, block: suspend () -> T): T {
        var granted: Entry? = null // set inside the state lock the moment the lease is counted, so a timeout or cancellation after that point still releases it
        try {
            admit(model, check) { granted = it }
            return block()
        } finally { granted?.let { release(it) } }
    }

    private suspend fun admit(model: BudgetedModel, check: () -> Unit, onGranted: (Entry) -> Unit): Entry {
        try {
            return withTimeout(waitTimeoutMs) {
                while (true) {
                    val wait = lock.withLock {
                        check()
                        var e = entries.getOrPut(model.name) { Entry(model) }
                        if (e.model !== model) { // a newer instance under the same name (a recreated engine): the old one is unloaded and replaced, so a later trim reaches the live sessions
                            if (e.leases > 0) return@withLock changed
                            if (e.resident) unloadLocked(e)
                            e = Entry(model); entries[model.name] = e
                        }
                        // heavy leases are exclusive, the same model included: two generations (or two captions) never run at once, each with its own native context
                        if (model.heavy && entries.values.any { it.model.heavy && it.leases > 0 }) return@withLock changed
                        if (e.resident) { e.leases++; e.lastUsedMs = now(); onGranted(e); return@withTimeout e }
                        // unload idle residents until the model fits (heavy: every idle heavy resident goes first)
                        for (o in entries.values.toList()) if (o !== e && o.resident && o.leases == 0 && (model.heavy && o.model.heavy)) unloadLocked(o)
                        while (resident() + model.estimatedBytes > ceilingBytes) {
                            val victim = entries.values.filter { it !== e && it.resident && it.leases == 0 }.minByOrNull { it.lastUsedMs } ?: break
                            unloadLocked(victim)
                        }
                        if (resident() + model.estimatedBytes > ceilingBytes) {
                            if (entries.values.any { it !== e && it.resident && it.leases > 0 }) return@withLock changed // a running model may free its bytes: wait
                            throw BudgetRefused("${model.name} does not fit the ${ceilingBytes / 1_000_000} MB model budget")
                        }
                        e.resident = true; e.leases++; e.lastUsedMs = now(); onGranted(e)
                        return@withTimeout e
                    }
                    wait.await()
                }
                @Suppress("UNREACHABLE_CODE") error("unreachable")
            }
        } catch (t: TimeoutCancellationException) { throw BudgetRefused("${model.name} waited too long for the model budget") }
    }

    /** Cleanup must finish even when the caller was cancelled: a leaked lease would pin a model resident for good. A memory-pressure trim that arrived during the lease is carried out here. */
    private suspend fun release(entry: Entry) = withContext(NonCancellable) {
        lock.withLock {
            entry.leases--; entry.lastUsedMs = now()
            if (entry.leases == 0 && entry.unloadWhenIdle && entry.resident) { entry.unloadWhenIdle = false; unloadLocked(entry) }
            val old = changed; changed = CompletableDeferred(); old.complete(Unit)
        }
    }

    private fun resident() = entries.values.filter { it.resident }.sumOf { it.model.estimatedBytes }

    private suspend fun unloadLocked(e: Entry) { e.model.unload(); e.resident = false }

    /** Memory pressure (`onTrimMemory`): every model that is not leased is unloaded now. */
    suspend fun trim() { lock.withLock { for (e in entries.values.toList()) if (e.resident) { if (e.leases == 0) unloadLocked(e) else e.unloadWhenIdle = true } }; wake() }

    /** Unloads [model] when it is no longer leased: at once when idle, else when its last lease ends (never under a running call). Does nothing when it is not resident. */
    suspend fun unloadWhenIdle(model: BudgetedModel) {
        lock.withLock { entries[model.name]?.takeIf { it.model === model && it.resident }?.let { e -> if (e.leases == 0) unloadLocked(e) else e.unloadWhenIdle = true } }
        wake()
    }

    /** Called by the idle timer: unloads every unleased resident model unused for [idleMs]. */
    suspend fun sweepIdle() { lock.withLock { val t = now(); for (e in entries.values.toList()) if (e.resident && e.leases == 0 && t - e.lastUsedMs >= (e.model.idleMs ?: idleMs)) unloadLocked(e) }; wake() }

    private suspend fun wake() { lock.withLock { val old = changed; changed = CompletableDeferred(); old.complete(Unit) } }

    /** What the budget counts as resident right now: the sum of the estimates of the resident models. */
    suspend fun residentBytes(): Long = lock.withLock { resident() }

    /** Test and diagnostics view: names of the resident models. */
    suspend fun residentNames(): List<String> = lock.withLock { entries.values.filter { it.resident }.map { it.model.name } }
}
