package com.rokid.context.phone.ui.settings.modelprivacy

import com.rokid.context.work.frames.detect.OwnedVehicle
import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

/**
 * Adds and removes vehicles OFF the main thread, one change at a time: a tap while a change runs is ignored (a second quick tap on a list that has not refreshed yet would otherwise remove a different row, since rows are
 * removed by position). The list is re-read and published after every change. The busy flag is cleared in finally.
 */
class VehicleChanges(
    private val scope: CoroutineScope, private val io: CoroutineContext,
    private val read: () -> List<VehicleRow>, private val add: (OwnedVehicle) -> Boolean, private val removeAt: (Int) -> Unit,
    private val shown: () -> List<VehicleRow>, private val publish: (List<VehicleRow>) -> Unit,
) {
    private val busy = AtomicBoolean(false)

    fun load(onDone: () -> Unit = {}) {
        scope.launch {
            try { publish(withContext(io) { read() }) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { /* unreadable store: the list stays as it is, Add still works */ }
            finally { onDone() }
        }
    }

    /** True when the entry is valid and will be saved (the answer cannot wait for the store). Refused while a change runs. */
    fun add(label: String, kind: String, plate: String): Boolean {
        val v = OwnedVehiclesStore.validate(label, kind, plate) ?: return false
        val now = shown()
        if (now.size >= OwnedVehiclesStore.MAX || now.any { it.plate == v.registration }) return false
        return change { add(v) }
    }

    fun remove(index: Int) { change { removeAt(index); true } }

    private fun change(work: () -> Boolean): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        scope.launch {
            try { publish(withContext(io) { work(); read() }) } finally { busy.set(false) }
        }
        return true
    }
}
