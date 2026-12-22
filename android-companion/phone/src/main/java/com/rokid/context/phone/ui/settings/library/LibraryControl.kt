package com.rokid.context.phone.ui.settings.library

import android.content.Context
import com.rokid.context.work.frames.detect.OwnedVehiclesStore
import com.rokid.context.work.frames.place.PlaceGraph
import com.rokid.context.work.library.ObjectLibrary
import com.rokid.context.work.library.ObjectOutcome
import com.rokid.context.work.library.ObjectRefusal
import com.rokid.context.work.mydetails.KeystoreSecureStore
import com.rokid.context.work.mydetails.RosterRead
import com.rokid.context.work.mydetails.AndroidKeystoreKeys
import com.rokid.context.work.mydetails.ReadOnlyKeys
import com.rokid.context.work.mydetails.SecureFaceVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.InputStream

/** What the Library screen needs (production: [AndroidLibraryControl]; tests: a fake). */
interface LibraryControl {
    val state: StateFlow<LibraryUiState>
    fun refresh()
    fun add(name: String, category: String, notes: String)
    fun update(id: String, name: String, category: String, notes: String)
    fun delete(id: String)
    /** Adds each picked file as a positive ("Looks like this") or negative ("Not this") example; each [open] runs off the main thread. */
    fun addPhotos(id: String, positive: Boolean, open: List<() -> InputStream?>)
    fun removePhoto(id: String, positive: Boolean, n: Int)
    fun dismissMessage()
    /** The system photo picker could not be opened: say so in words. */
    fun pickerUnavailable()
    /** The screen has opened the new object's detail. */
    fun createdShown()
    /** The stored thumbnail bytes, or null. */
    suspend fun photo(id: String, positive: Boolean, n: Int): ByteArray?
}

class AndroidLibraryControl(
    private val app: Context,
    private val library: ObjectLibrary = ObjectLibrary(KeystoreSecureStore(app.applicationContext)),
    /** The people roster for a look only: its own vault over a store that never creates a key (a missing key reads as Unreadable, never as nobody) and never sweeps. */
    private val roster: suspend () -> RosterRead = { SecureFaceVault(KeystoreSecureStore(app.applicationContext, ReadOnlyKeys(AndroidKeystoreKeys))).peopleReadOnly() },
) : LibraryControl {
    private val flow = MutableStateFlow(LibraryUiState())
    override val state: StateFlow<LibraryUiState> = flow.asStateFlow()
    /** Running operations: the screen is busy while any runs; each clears its own count in finally. */
    private val running = java.util.concurrent.atomic.AtomicInteger()
    /** A safety net: an exception nothing caught never reaches the app's crash handler from this scope. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> flow.update { it.copy(busy = running.get() > 0, loading = false, message = LibraryModel.FAILED, messageIsError = true) } })

    fun close() { scope.cancel() }

    override fun refresh() { scope.launch { reload() } }

    /** Re-reads every list; [message] (when not null) replaces the shown one. A part that cannot be read keeps what the screen showed for it. Cancellation is never swallowed. */
    private suspend fun reload(message: String? = null, isError: Boolean = false, created: String? = null) {
        val roster = try { roster() } catch (e: CancellationException) { throw e } catch (_: Exception) { RosterRead.Unreadable }
        val vehicles = try { OwnedVehiclesStore(app).kinds().map { LibraryVehicle(it) } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val places = try { PlaceGraph.pins(app).pins().map { it.name } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val objects = try { library.list() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        flow.update { s ->
            s.copy(
                loading = false, busy = running.get() > 0,
                people = (roster as? RosterRead.Roster)?.people?.map { LibraryPerson(it.name, it.relation, it.thumbnail) } ?: emptyList(),
                peopleUnreadable = (roster as? RosterRead.Roster)?.unknown?.size ?: 0, peopleBlocked = roster is RosterRead.Unreadable,
                vehicles = vehicles ?: s.vehicles, places = places ?: s.places,
                objects = objects?.objects ?: s.objects, unreadableObjects = objects?.unreadable ?: s.unreadableObjects, hiddenFiles = objects?.hidden ?: s.hiddenFiles, objectsReadable = objects != null,
                created = created ?: s.created, message = message, messageIsError = isError,
            )
        }
    }

    /** Runs [block] as one operation: the busy count is raised before and cleared in finally, and the lists are re-read at the end. [block] returns the message to show (null = none) and whether it is an error. */
    private fun operation(block: suspend () -> Pair<String?, Boolean>) {
        scope.launch {
            running.incrementAndGet(); flow.update { it.copy(busy = true, message = null) }
            val result = try { block() } finally { running.decrementAndGet() }
            reload(result.first, result.second)
        }
    }

    override fun add(name: String, category: String, notes: String) {
        scope.launch {
            running.incrementAndGet(); flow.update { it.copy(busy = true, message = null) }
            val outcome = try { library.add(name, category, notes) } finally { running.decrementAndGet() }
            when (outcome) {
                is ObjectOutcome.Done -> reload(created = outcome.value)
                is ObjectOutcome.Refused -> reload(LibraryModel.refusal(outcome.why), true)
            }
        }
    }

    override fun update(id: String, name: String, category: String, notes: String) = operation { (library.update(id, name, category, notes) as? ObjectOutcome.Refused)?.let { LibraryModel.refusal(it.why) to true } ?: (null to false) }

    override fun delete(id: String) = operation { (library.delete(id) as? ObjectOutcome.Refused)?.let { LibraryModel.refusal(it.why) to true } ?: (null to false) }

    override fun addPhotos(id: String, positive: Boolean, open: List<() -> InputStream?>) = operation {
        var added = 0; val refused = ArrayList<ObjectRefusal>()
        for (o in open) when (val r = library.addPhoto(id, positive, o)) { is ObjectOutcome.Done -> added++; is ObjectOutcome.Refused -> refused += r.why }
        LibraryModel.photosReport(added, refused) to refused.isNotEmpty()
    }

    override fun removePhoto(id: String, positive: Boolean, n: Int) = operation { (library.removePhoto(id, positive, n) as? ObjectOutcome.Refused)?.let { LibraryModel.refusal(it.why) to true } ?: (null to false) }

    override fun pickerUnavailable() { flow.update { it.copy(message = LibraryModel.PICKER_UNAVAILABLE, messageIsError = true) } }

    override fun dismissMessage() { flow.update { it.copy(message = null) } }

    override fun createdShown() { flow.update { it.copy(created = null) } }

    override suspend fun photo(id: String, positive: Boolean, n: Int): ByteArray? = library.photo(id, positive, n)

    init { refresh() }
}
