package com.rokid.context.phone.ui.settings.memory

import com.rokid.context.core.log.PcLog
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.rokid.context.work.frames.scene.WatchListStore
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rokid.context.memory.DbEncryption
import com.rokid.context.memory.MemorySettings
import com.rokid.context.memory.MemorySettingsStore
import com.rokid.context.phone.ui.settings.ChoiceRow
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.PrimaryAction
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SettingsPage
import com.rokid.context.phone.ui.settings.SwitchRow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/** The phone's view of the encryption toggle (Task 14 applies it at the next start). */
interface EncryptionControl {
    fun status(): DbEncryption.Status
    fun request(encrypted: Boolean)
}

data class MemorySettingsUiState(
    val settings: MemorySettings = MemorySettings(),
    val storage: String = "",
    val encryptionOn: Boolean = false,
    val encryptionNote: String? = null,
    val reviewCount: Int = 0,
    val busy: Boolean = false,
    /** 0 = none, 1 = first "Delete all?" dialog, 2 = second, final confirm. */
    val confirmStep: Int = 0,
    val notice: String? = null,
    /** Slice 1.4.2: pinned places with a reference Moment: Delete all deletes them too (pins without one stay). Counted when the dialog opens. */
    val pinsGoing: com.rokid.context.work.frames.place.PinsGoing = com.rokid.context.work.frames.place.PinsGoing.NONE,
    /** The pin lookup of the open Delete all dialog has finished (successfully or not). Until it did, and when it failed, neither dialog button proceeds: the pins that would go are unknown. */
    val pinsChecked: Boolean = false,
    /** The pin lookup failed and the user chose "Delete all, keep pins": the wipe is bound to an EMPTY pin set (no pin is deleted), so Delete all is never impossible. */
    val keepPins: Boolean = false,
    /** Retention P2: the read-only "what clean-up would remove next" lines (counts only). Empty until read, and empty when the read failed. */
    val retentionPreview: List<String> = emptyList(),
) {
    val deleteAllConfirmable: Boolean get() = pinsChecked && (!pinsGoing.failed || keepPins)
    /** The pin ids the wipe may delete: none when the lookup failed (keep pins), else exactly the ones the dialog named. */
    val confirmedPinIds: Set<String> get() = if (pinsGoing.failed || keepPins) emptySet() else pinsGoing.ids
}

class MemorySettingsViewModel(
    /** Prefs-backed (lazy in SettingsDeps): reached only on [work], never in the ViewModel factory on Main (review M7). */
    private val store: () -> MemorySettingsStore,
    private val encryption: EncryptionControl,
    private val usedBytes: suspend () -> Long,
    /** Returns the wipe's typed outcome in production ([com.rokid.context.orchestration.forget.ForgetActions.Outcome.CACHE_CLEANUP_FAILED] = history deletion still owed); tests may return anything. */
    private val wipe: suspend (Set<String>) -> Any?,
    private val export: suspend () -> File,
    private val share: (File) -> Unit,
    reviewCount: Flow<Int>,
    /** Prefs reads/commits, file sizes, the wipe and the export run here, never on Main. */
    private val work: CoroutineDispatcher = Dispatchers.IO,
    /** Slice 1.4.2: how many pins reference a Moment (they go with Delete all). */
    private val pinsGoing: suspend () -> com.rokid.context.work.frames.place.PinsGoing = { com.rokid.context.work.frames.place.PinsGoing.NONE },
    /** Retention P2: the preview lines (read-only, counts only); null or a failure shows nothing. */
    private val retentionPreview: suspend () -> List<String>? = { null },
) : ViewModel() {
    private val _state = MutableStateFlow(MemorySettingsUiState())
    val state: StateFlow<MemorySettingsUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch { withContext(work) { store() }.settings.collect { s -> _state.update { it.copy(settings = s) }; refreshStorage() } }
        viewModelScope.launch { reviewCount.collect { n -> _state.update { it.copy(reviewCount = n) } } }
        viewModelScope.launch { refreshEncryption() }
    }

    fun setRecall(h: Int) = edit { it.copy(recallHours = h) }
    fun setQuota(mb: Int) = edit { it.copy(quotaMb = mb) }
    fun setPhotoDays(d: Int) = edit { it.copy(photoDays = d) }
    fun setSkippedPhotoDays(d: Int) = edit { it.copy(skippedPhotoDays = d) }
    fun setCaptionDays(d: Int) = edit { it.copy(captionDays = d) }
    fun setClusterSummaryDays(d: Int) = edit { it.copy(clusterSummaryDays = d) }
    fun setImageVectorDays(d: Int) = edit { it.copy(imageVectorDays = d) }

    private fun edit(transform: (MemorySettings) -> MemorySettings) { viewModelScope.launch(work) { store().update(transform) } }

    fun setEncryption(on: Boolean) = viewModelScope.launch {
        withContext(work) { encryption.request(on) }
        refreshEncryption()
    }

    fun export() = busy {
        val f = withContext(work) { export.invoke() }
        share(f)
        _state.update { it.copy(notice = "Export ready") }
    }

    fun askDeleteAll() {
        _state.update { it.copy(confirmStep = 1, notice = null, pinsGoing = com.rokid.context.work.frames.place.PinsGoing.NONE, pinsChecked = false, keepPins = false) }
        viewModelScope.launch { val n = runCatching { withContext(work) { pinsGoing() } }.getOrDefault(com.rokid.context.work.frames.place.PinsGoing.FAILED); _state.update { if (it.confirmStep == 0) it else it.copy(pinsGoing = n, pinsChecked = true) } }
    }
    fun cancelDeleteAll() = _state.update { it.copy(confirmStep = 0, keepPins = false) }
    /** The pin lookup failed: Delete all can still go ahead, with NO pin deleted (an empty confirmed set). */
    fun keepPinsAndDelete() = _state.update { if (it.confirmStep > 0 && it.pinsChecked && it.pinsGoing.failed) it.copy(keepPins = true) else it }
    fun confirmDeleteAll() {
        if (!_state.value.deleteAllConfirmable) return // the pins that would go are not known (lookup running or failed): nothing proceeds
        when (_state.value.confirmStep) {
            1 -> _state.update { it.copy(confirmStep = 2) }
            2 -> {
                // Review M5: an export still running blocks the wipe; say so rather than closing silently.
                if (_state.value.busy) { _state.update { it.copy(confirmStep = 0, notice = "Export in progress — try again") }; return }
                val confirmed = _state.value.confirmedPinIds // the wipe deletes exactly the pins the dialog named (none after a failed lookup)
                _state.update { it.copy(confirmStep = 0) }
                busy {
                    val result = withContext(work) { wipe(confirmed) }
                    // Codex place r3 P2: while a place-history deletion is still owed, never say everything was deleted (it finishes automatically, at start and at the next Forget).
                    val pending = result == com.rokid.context.orchestration.forget.ForgetActions.Outcome.CACHE_CLEANUP_FAILED
                    _state.update { it.copy(notice = if (pending) DELETE_ALL_PENDING_NOTICE else "Everything was deleted") }; refreshStorage()
                }
            }
        }
    }

    private suspend fun refreshEncryption() {
        val s = withContext(work) { encryption.status() }
        val target = s.pendingTarget
        _state.update {
            it.copy(
                encryptionOn = target ?: (s.encrypted == true),
                encryptionNote = when {
                    target == true -> ENCRYPTION_ON_NOTE
                    target == false -> ENCRYPTION_OFF_NOTE
                    s.lastChangeFailed -> "The last change didn't finish — your memory is unchanged"
                    else -> null
                },
            )
        }
    }

    private suspend fun refreshStorage() {
        val used = try { withContext(work) { usedBytes() } } catch (c: CancellationException) { throw c } catch (e: Exception) {
            PcLog.i(TAG, "storage size unavailable (${e.javaClass.simpleName})"); 0L
        }
        val preview = try { withContext(work) { retentionPreview() } } catch (c: CancellationException) { throw c } catch (e: Exception) { null }
        _state.update { it.copy(storage = "${used / (1024 * 1024)} MB of ${it.settings.quotaMb} MB", retentionPreview = preview ?: emptyList()) }
    }

    private fun busy(block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, notice = null) }
        viewModelScope.launch {
            try { block() } catch (c: CancellationException) { throw c } catch (e: com.rokid.context.orchestration.DataOpGate.DeleteRunning) {
                _state.update { it.copy(notice = "A delete is running — try again") }
            } catch (e: com.rokid.context.orchestration.DataOpGate.WriteInProgress) {
                _state.update { it.copy(notice = "A save is running — try again") }
            } catch (e: com.rokid.context.orchestration.DataOpGate.ExportInProgress) {
                _state.update { it.copy(notice = "Export in progress — try again") }
            } catch (e: com.rokid.context.work.frames.place.PinArmFailed) {
                _state.update { it.copy(notice = com.rokid.context.phone.ui.memory.ForgetCopy.PIN_PREP_FAILED) }
            } catch (e: Exception) {
                PcLog.i(TAG, "memory action failed (${e.javaClass.simpleName})")
                _state.update { it.copy(notice = "That didn't work — try again") }
            } finally { _state.update { it.copy(busy = false) } }
        }
    }

    companion object {
        private const val TAG = "MemorySettings"
        /** Task 14 applies the change when the database next opens; the hub service keeps the process alive (review M6). */
        private const val RESTART_HINT = "Restart the app to apply: Android Settings › Apps › Proactive Context › Force stop, then open it again."
        /** Delete all went through but a place-history deletion is still owed: it finishes automatically (at the next start and at the next Forget). */
        const val DELETE_ALL_PENDING_NOTICE = "Deleted. Some cleanup will finish automatically."
        const val ENCRYPTION_ON_NOTE = "Turns on after Proactive Context restarts. $RESTART_HINT"
        const val ENCRYPTION_OFF_NOTE = "Turns off after Proactive Context restarts. $RESTART_HINT"

        /** Retention v3 (K2): what Quick recall does. Clean-up never deletes text; only Forget does. */
        fun retentionNote(s: com.rokid.context.memory.MemorySettings): String =
            "Details from your photos stay in quick recall for ${recallLabel(s.recallHours)}. After that they are kept for your Moments, cards, nudges and answers, and for questions about a day, but leave everyday search. " +
                "Nothing you saw is deleted by clean-up; only Forget removes text. Photos follow the Photos setting and the storage cap."

        fun recallLabel(h: Int): String = if (h % 24 == 0 && h >= 168) "${h / 24} days" else "$h h"

        /** Retention v3 (K2, K6): what the storage cap does. */
        const val CAP_NOTE = "Over the cap, the oldest photos are removed first (never text, never a photo you marked, pinned or got a place card for, and none younger than 14 days). It is enforced only when Pause clean-up is off: with Pause clean-up on, nothing is deleted automatically."

        /** Retention v3 (K4): Auto-delete details is designed but NOT in this build. */
        const val NO_AUTO_DELETE_NOTE = "There is no automatic text deletion in this version. Only Forget removes details."


        const val UPGRADE_NOTE = "Photos you already have are kept at least 7 days from this update."

        /** Ruling 13 / fix round 1 I2: every photo taken before the update is kept 7 days from the stamp, whatever its kind; shown while that holds. */
        fun upgradeNote(s: MemorySettings, nowMs: Long = System.currentTimeMillis()): String? =
            if (s.perKindSince == 0L || nowMs < s.perKindSince + 7 * 24 * 3_600_000L) UPGRADE_NOTE else null

        /** Image vectors drive photo search: shorter than captions, old photos are findable only by their text. */
        fun vectorsShorterThanCaptions(s: MemorySettings): Boolean =
            s.imageVectorDays != MemorySettings.FOREVER && (s.captionDays == MemorySettings.FOREVER || s.imageVectorDays < s.captionDays)

        const val VECTOR_WARNING = "Image vectors expire before captions: older photos can then only be found by their caption text."

        /** "7 days", "Forever", and "Next clean-up" for a skipped-photo window of 0. */
        fun keepLabel(days: Int, zeroLabel: String = "0 days"): String = when (days) {
            MemorySettings.FOREVER -> "Forever"; 0 -> zeroLabel; 1 -> "1 day"; else -> "$days days"
        }
    }
}

@Composable
fun MemorySettingsScreen(
    state: MemorySettingsUiState,
    onBack: () -> Unit,
    onRecall: (Int) -> Unit,
    onQuota: (Int) -> Unit,
    onEncryption: (Boolean) -> Unit,
    onExport: () -> Unit,
    onAskDeleteAll: () -> Unit,
    onConfirmDeleteAll: () -> Unit,
    onCancelDeleteAll: () -> Unit,
    onOpenReview: () -> Unit,
    onPhotoDays: (Int) -> Unit = {},
    onSkippedPhotoDays: (Int) -> Unit = {},
    onCaptionDays: (Int) -> Unit = {},
    onClusterSummaryDays: (Int) -> Unit = {},
    onImageVectorDays: (Int) -> Unit = {},
    watchList: List<String> = WatchListStore.DEFAULTS,
    onWatchListSave: (List<String>) -> Unit = {},
    onWatchListReset: () -> Unit = {},
    onKeepPinsDeleteAll: () -> Unit = {},
) {
    val s = state.settings
    SettingsPage("Memory", onBack, tag = "memory_settings") {
        item {
            SettingsCard {
                Text("Quick recall", style = MaterialTheme.typography.titleMedium)
                val recall = MemorySettingsStore.RECALL_HOURS
                ChoiceRow("Quick recall", recall.map { MemorySettingsViewModel.recallLabel(it) }, recall.indexOf(s.recallHours), { onRecall(recall[it]) }, tag = "retention_recall")
                NoticeText(MemorySettingsViewModel.retentionNote(s), tag = "retention_note")
                NoticeText(MemorySettingsViewModel.NO_AUTO_DELETE_NOTE, tag = "retention_no_auto_delete_note")
            }
        }
        item {
            SettingsCard {
                Text("Keep by kind", style = MaterialTheme.typography.titleMedium)
                val photo = MemorySettingsStore.PHOTO_DAYS; val skipped = MemorySettingsStore.SKIPPED_DAYS; val kind = MemorySettingsStore.LONG_KIND_DAYS
                fun label(d: Int, zero: String = "0 days") = MemorySettingsViewModel.keepLabel(d, zero)
                ChoiceRow("Photos", photo.map { label(it) }, photo.indexOf(s.photoDays), { onPhotoDays(photo[it]) }, tag = "retention_photo")
                ChoiceRow("Skipped photos", skipped.map { label(it, "Next clean-up") }, skipped.indexOf(s.skippedPhotoDays), { onSkippedPhotoDays(skipped[it]) }, tag = "retention_skipped")
                ChoiceRow("Image vectors", kind.map { label(it) }, kind.indexOf(s.imageVectorDays), { onImageVectorDays(kind[it]) }, tag = "retention_vector")
                MemorySettingsViewModel.upgradeNote(s)?.let { NoticeText(it, tag = "retention_upgrade_note") }
            }
        }
        item {
            SettingsCard {
                Text("Storage", style = MaterialTheme.typography.titleMedium)
                NoticeText(state.storage, tag = "storage_used")
                val quotas = listOf(50, 100, 250, 500, 1_000, 2_000, 3_000, 4_000, 5_000)
                val options = (quotas + s.quotaMb).distinct().sorted()
                ChoiceRow("Storage cap", options.map { "$it MB" }, options.indexOf(s.quotaMb), { onQuota(options[it]) }, tag = "quota")
                NoticeText(MemorySettingsViewModel.CAP_NOTE, tag = "quota_note")
                if (state.retentionPreview.isNotEmpty()) {
                    Text("Coming up", style = MaterialTheme.typography.titleSmall)
                    state.retentionPreview.forEachIndexed { i, line -> NoticeText(line, tag = "retention_preview_$i") }
                }
                SwitchRow("Encrypt memory", "Protects the memory database with a key kept in this phone", state.encryptionOn, onEncryption, tag = "encryption")
                state.encryptionNote?.let { NoticeText(it, tag = "encryption_note") }
            }
        }
        item { SettingsCard { WatchListRow(watchList, onWatchListSave, onWatchListReset) } }
        item {
            SettingsCard {
                SecondaryAction(if (state.reviewCount > 0) "Needs review (${state.reviewCount})" else "Needs review", onOpenReview, tag = "open_review")
                SecondaryAction("Export memories", onExport, tag = "export", enabled = !state.busy)
                PrimaryAction("Delete all", onAskDeleteAll, tag = "delete_all", enabled = !state.busy)
                state.notice?.let { NoticeText(it, tag = "memory_notice") }
            }
        }
    }
    if (state.confirmStep > 0) {
        AlertDialog(
            onDismissRequest = onCancelDeleteAll,
            title = { Text(if (state.confirmStep == 1) "Delete all memories?" else "Are you sure?") },
            text = { Text((if (state.confirmStep == 1) "Every memory, photo, answer and nudge will be removed. The Watch and Image intent sources and \"Send matching photos with questions\" also turn off, and your My car list is cleared." else "This can't be undone. Delete every memory, photo and answer?") + (if (state.pinsChecked && state.pinsGoing.failed) (if (state.keepPins) " Pinned places will be kept." else " Pinned places could not be checked: try again, or delete all and keep your pins.") else MemorySettingsCopy.pinsLine(state.pinsGoing.count, state.pinsGoing.names))) },
            confirmButton = { TextButton(onClick = onConfirmDeleteAll, enabled = state.deleteAllConfirmable, modifier = Modifier.testTag("delete_confirm")) { Text(if (state.confirmStep == 1) "Continue" else "Delete everything") } },
            dismissButton = {
                Row {
                    if (state.pinsChecked && state.pinsGoing.failed && !state.keepPins) TextButton(onClick = onKeepPinsDeleteAll, modifier = Modifier.testTag("delete_keep_pins")) { Text("Delete all, keep pins") }
                    TextButton(onClick = onCancelDeleteAll, modifier = Modifier.testTag("delete_cancel")) { Text("Cancel") }
                }
            },
        )
    }
}

/** "Watch list": things worth a photo, as one comma-separated field. Save normalises (trim, dedupe, caps); Reset restores the defaults. */
@Composable
fun WatchListRow(items: List<String>, onSave: (List<String>) -> Unit, onReset: () -> Unit) {
    var text by remember(items) { mutableStateOf(items.joinToString(", ")) }
    Text("Watch list", style = MaterialTheme.typography.titleMedium)
    NoticeText("Photos of these things are kept as important. Separate items with commas.", tag = "watch_list_note")
    OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.testTag("watch_list_field"))
    SecondaryAction("Save", { onSave(text.split(',')) }, tag = "watch_list_save")
    SecondaryAction("Reset to defaults", onReset, tag = "watch_list_reset")
}

/** Fixed copy of the Delete all dialog. */
object MemorySettingsCopy {
    /** Slice 1.4.2: a pin whose reference Moment is wiped is wiped too; the dialog names how many. Empty when none. */
    fun pinsLine(pins: Int, names: List<String> = emptyList()): String = if (pins <= 0) "" else " " + com.rokid.context.phone.ui.memory.ForgetScopeCopy.pinsLine(pins, names) + " Pins without a Moment stay."
}
