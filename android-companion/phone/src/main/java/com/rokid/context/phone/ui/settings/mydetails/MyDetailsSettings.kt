package com.rokid.context.phone.ui.settings.mydetails

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.PrimaryAction
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SettingsPage
import com.rokid.context.work.mydetails.DetailCounts
import com.rokid.context.work.mydetails.DetailKind
import com.rokid.context.work.mydetails.MyDetailsPack
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.PackResult
import com.rokid.context.work.mydetails.Refusal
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

/** What the My details screen shows: how many entries of each kind (never their values) and the last import's result. */
data class MyDetailsUiState(val counts: DetailCounts = DetailCounts(), val loading: Boolean = true, val busy: Boolean = false, val message: String? = null, val messageIsError: Boolean = false)

/** The screen's words, pure so a JVM test pins them. Nothing here can carry a personal value: counts and reasons only. */
object MyDetailsModel {
    const val TITLE = "My details"
    const val ROW_TITLE = "My details"
    const val ROW_SUBTITLE = "Vehicles, people and devices, kept encrypted on this phone"
    const val NOTE = "Your vehicles, people with their photos, Bluetooth devices, places and labelled numbers (a flat or desk number, say). Build a my-details.zip on your computer and import it here. The phone checks it, keeps only an encrypted copy and never saves the zip itself. The details stay on this phone, out of backups and transfers. Importing replaces what is here."
    const val IMPORT = "Import pack"
    const val WIPE = "Wipe my details"
    const val WIPE_TITLE = "Wipe all My details?"
    const val WIPE_TEXT = "This deletes every vehicle, person, photo, device, place and number kept here, and every object in Library > Objects with its photos. Your memories are not touched."
    const val LOADING = "Loading…"
    const val WIPED = "My details were wiped."
    const val FAILED = "That did not work. Try again."
    const val NOT_REMOVED = "Some entries could not be removed. Try again."
    const val OLD_COPY_KEPT = " The old copy could not be removed yet; it will be retried."
    const val NOTHING_TO_IMPORT = "Nothing was read from that file. Nothing was imported."
    const val NOT_STORED = "The pack is fine but could not be stored on this phone. Your earlier details are unchanged."

    /** One line per kind, e.g. "People: 3 (7 photos)". */
    fun line(kind: DetailKind, c: DetailCounts): String = when (kind) {
        DetailKind.VEHICLES -> "Vehicles: ${c.vehicles}"
        DetailKind.PEOPLE -> "People: ${c.people} (${c.photos} photos)"
        DetailKind.BLUETOOTH -> "Bluetooth devices: ${c.bluetooth}"
        DetailKind.PLACES -> "Places: ${c.places}"
        DetailKind.NUMBERS -> "Numbers: ${c.numbers}"
    }

    fun count(kind: DetailKind, c: DetailCounts): Int = when (kind) {
        DetailKind.VEHICLES -> c.vehicles; DetailKind.PEOPLE -> c.people; DetailKind.BLUETOOTH -> c.bluetooth; DetailKind.PLACES -> c.places; DetailKind.NUMBERS -> c.numbers
    }

    fun removeLabel(kind: DetailKind): String = "Remove " + when (kind) {
        DetailKind.VEHICLES -> "vehicles"; DetailKind.PEOPLE -> "people"; DetailKind.BLUETOOTH -> "devices"; DetailKind.PLACES -> "places"; DetailKind.NUMBERS -> "numbers"
    }

    /** Why a pack was refused, in plain words. */
    fun refusal(r: Refusal): String = (when (r) {
        Refusal.TOO_BIG -> "The pack is too big (50 MB at most, and 5 MB for each photo)."
        Refusal.TOO_MANY_ENTRIES -> "The pack has more entries than allowed (500 files, 10 vehicles, 200 people, 8 photos each, 50 devices, 100 places, 100 numbers)."
        Refusal.BAD_MANIFEST -> "That is not a My details pack: manifest.json is missing or unreadable, or a file is not listed in it."
        Refusal.BAD_VERSION -> "This pack is a version this app does not know."
        Refusal.BAD_PATH -> "The pack has a file name that is not allowed."
        Refusal.BAD_FILE_TYPE -> "The pack has a file that is not allowed: only manifest.json and real .jpg, .jpeg or .png photos."
        Refusal.MISSING_PHOTO -> "A photo named in the manifest is not in the zip."
        Refusal.DUPLICATE -> "The pack lists the same file, plate or device twice."
        Refusal.BAD_VALUE -> "A value in the pack is not valid (a blank name, a bad plate, address or location)."
    }) + " Nothing was imported."

    fun imported(c: DetailCounts): String = "Imported: ${c.vehicles} vehicles, ${c.people} people, ${c.bluetooth} devices, ${c.places} places, ${c.numbers} numbers. What was here before was replaced."
}

/** What the screen needs (production: [AndroidMyDetailsControl]; tests: a fake). */
interface MyDetailsControl {
    val state: StateFlow<MyDetailsUiState>
    /** Reads the picked file ([open] runs off the main thread), checks it and, only if all of it is valid, replaces the stored details. */
    fun importPack(open: () -> InputStream?)
    fun remove(kind: DetailKind)
    fun wipe()
    fun refresh()
}

class AndroidMyDetailsControl(app: Context, private val details: MyDetailsStore = MyDetailsStore(app.applicationContext)) : MyDetailsControl {
    private val flow = MutableStateFlow(MyDetailsUiState())
    override val state: StateFlow<MyDetailsUiState> = flow.asStateFlow()
    /** A safety net: an exception nothing caught never reaches the app's crash handler from this scope. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> flow.update { it.copy(busy = false, loading = false, message = MyDetailsModel.FAILED, messageIsError = true) } })

    /** The counts, or null when the store cannot be listed (a failure that may pass): the screen then keeps what it showed. Cancellation is never swallowed. */
    private suspend fun countsOrNull(): DetailCounts? = try { details.counts() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

    /** Cancels the control's own scope: the route calls it when the screen leaves. */
    fun close() { scope.cancel() }

    override fun refresh() { scope.launch { try { details.retryCleanup() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }; val c = countsOrNull(); flow.update { it.copy(counts = c ?: it.counts, loading = false) } } }

    override fun importPack(open: () -> InputStream?) {
        flow.update { it.copy(busy = true, message = null) }     // set on the caller's thread, before the coroutine starts: a tap right after cannot beat it
        scope.launch {
            val bytes = try { open()?.use(::readBounded) } catch (_: Exception) { null }
            val msg: Pair<String, Boolean> = when {
                bytes == null -> MyDetailsModel.NOTHING_TO_IMPORT to true
                bytes.size > MyDetailsPack.MAX_ZIP_BYTES -> MyDetailsModel.refusal(Refusal.TOO_BIG) to true
                else -> when (val r = MyDetailsPack.parse(bytes)) {
                    is PackResult.Refused -> MyDetailsModel.refusal(r.reason) to true
                    is PackResult.Ok -> if (details.import(r.pack)) (MyDetailsModel.imported(countsOrNull() ?: DetailCounts()) + (if (details.cleanupOwed()) MyDetailsModel.OLD_COPY_KEPT else "")) to false else MyDetailsModel.NOT_STORED to true
                }
            }
            val c = countsOrNull(); flow.update { it.copy(busy = false, message = msg.first, messageIsError = msg.second, counts = c ?: it.counts, loading = false) }
        }.clearBusyWhenDone()
    }

    /** Busy never outlives its job: a cancelled or failed write (even one cancelled before it started) clears the flag here. */
    private fun kotlinx.coroutines.Job.clearBusyWhenDone() { invokeOnCompletion { flow.update { it.copy(busy = false) } } }

    /** At most one byte more than the limit: enough to know it is too big without holding a huge file. */
    private fun readBounded(i: InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(64 * 1024); var total = 0
        while (total <= MyDetailsPack.MAX_ZIP_BYTES) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); total += n }
        return out.toByteArray()
    }

    override fun remove(kind: DetailKind) {
        flow.update { it.copy(busy = true) }
        scope.launch {
            var ok = false
            try { ok = try { details.clear(kind); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false } }
            finally { val c = countsOrNull(); flow.update { it.copy(busy = false, message = if (ok) null else MyDetailsModel.NOT_REMOVED, messageIsError = !ok, counts = c ?: it.counts) } }
        }.clearBusyWhenDone()
    }

    override fun wipe() {
        flow.update { it.copy(busy = true) }
        scope.launch {
            var ok = false
            try { ok = try { details.wipeDetails(); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { false } }
            finally { val c = countsOrNull(); flow.update { it.copy(busy = false, message = if (ok) MyDetailsModel.WIPED else MyDetailsModel.NOT_REMOVED, messageIsError = !ok, counts = c ?: it.counts) } }
        }.clearBusyWhenDone()
    }

    init { refresh() }
}

/** The route wires the system file picker through [pickPack] (the destination owns the launcher; this file never touches a Context). */
@Composable
fun MyDetailsRoute(control: MyDetailsControl, back: () -> Unit, pickPack: () -> Unit, openPeople: () -> Unit = {}, openVehicles: () -> Unit = {}) {
    val state by control.state.collectAsStateWithLifecycle()
    DisposableEffect(control) { onDispose { (control as? AndroidMyDetailsControl)?.close() } }
    // the click re-checks the live flag: the screen's own copy may be a frame behind
    MyDetailsScreen(state, back, pickPack, control::remove, control::wipe, { if (!control.state.value.busy) openPeople() }, { if (!control.state.value.busy) openVehicles() })
}

@Composable
fun MyDetailsScreen(state: MyDetailsUiState, back: () -> Unit, onImport: () -> Unit, onRemove: (DetailKind) -> Unit, onWipe: () -> Unit, onOpenPeople: (() -> Unit)? = null, onOpenVehicles: (() -> Unit)? = null) {
    var confirmWipe by remember { mutableStateOf(false) }
    SettingsPage(MyDetailsModel.TITLE, back, tag = "my_details_settings") {
        item {
            SettingsCard {
                NoticeText(MyDetailsModel.NOTE, tag = "my_details_note")
                PrimaryAction(MyDetailsModel.IMPORT, onImport, tag = "my_details_import", enabled = !state.busy)
                state.message?.let { NoticeText(it, error = state.messageIsError, tag = "my_details_message") }
            }
        }
        item {
            SettingsCard {
                if (state.loading) { NoticeText(MyDetailsModel.LOADING, tag = "my_details_loading"); return@SettingsCard }
                DetailKind.entries.forEach { k ->
                    // only the kinds with a page of their own open it; the rest stay plain text
                    // not while a write runs: leaving would dispose the screen and cancel it
                    val open = if (state.busy) null else when (k) { DetailKind.PEOPLE -> onOpenPeople; DetailKind.VEHICLES -> onOpenVehicles; else -> null }
                    val dest = if (k == DetailKind.PEOPLE) "People settings" else "My vehicles"
                    Box(if (open != null) Modifier.fillMaxWidth().clickable(onClickLabel = "Open $dest", role = Role.Button, onClick = open).semantics { contentDescription = MyDetailsModel.line(k, state.counts) + ", opens $dest" }.testTag("my_details_open_${k.name.lowercase()}") else Modifier) {
                        NoticeText(MyDetailsModel.line(k, state.counts), tag = "my_details_count_${k.name.lowercase()}")
                    }
                    SecondaryAction(MyDetailsModel.removeLabel(k), { onRemove(k) }, tag = "my_details_remove_${k.name.lowercase()}", enabled = MyDetailsModel.count(k, state.counts) > 0 && !state.busy)
                }
            }
        }
        item { SettingsCard { SecondaryAction(MyDetailsModel.WIPE, { confirmWipe = true }, tag = "my_details_wipe", enabled = !state.busy && state.counts.total > 0) } }
    }
    if (confirmWipe) AlertDialog(
        onDismissRequest = { confirmWipe = false }, modifier = Modifier.testTag("my_details_wipe_dialog"),
        title = { Text(MyDetailsModel.WIPE_TITLE) }, text = { Text(MyDetailsModel.WIPE_TEXT) },
        confirmButton = { TextButton({ confirmWipe = false; onWipe() }, Modifier.testTag("my_details_wipe_confirm")) { Text("Wipe") } },
        dismissButton = { TextButton({ confirmWipe = false }, Modifier.testTag("my_details_wipe_cancel")) { Text("Keep") } },
    )
}
