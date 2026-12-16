package com.rokid.context.phone.ui.settings.people

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.FaceEnrolment
import com.rokid.context.orchestration.forget.OnDeviceModels
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.PrimaryAction
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SettingsPage
import com.rokid.context.phone.ui.settings.SwitchRow
import com.rokid.context.phone.ui.settings.TextFieldRow
import com.rokid.context.work.frames.detect.DetectionEngines
import com.rokid.context.work.frames.detect.DetectionProgress
import com.rokid.context.work.frames.detect.ModelLine
import com.rokid.context.phone.ui.settings.ScanProgressRow
import com.rokid.context.work.frames.detect.FaceNames
import com.rokid.context.work.frames.detect.FaceVaults
import com.rokid.context.work.mydetails.FaceFromDetails
import com.rokid.context.work.mydetails.MyDetailsStore
import com.rokid.context.work.mydetails.RelationLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One enrolled person as the screen shows it. The thumbnail is a small JPEG (or null). */
class PersonRow(val id: String, val name: String, val thumbnail: ByteArray?, val relation: String? = null)

/** What the outcome of the last add or remove was (shown once, in words). */
enum class PeopleMessage { ADDED, REMOVED, NO_FACE, FACE_TOO_SMALL, TOO_MANY_PHOTOS, NAME_INVALID, NAME_TAKEN, NO_PHOTOS, MODELS_UNAVAILABLE, FAILED }

/** What one "Enrol from My details" run did. */
data class DetailsReport(val enrolled: Int, val skipped: Int, val noFace: Int, val tooSmall: Int, val other: Int, val remaining: Int)

data class PeopleUiState(
    val switchOn: Boolean = false, val masterOn: Boolean = false, val people: List<PersonRow> = emptyList(), val busy: Boolean = false, val message: PeopleMessage? = null,
    /** v1.4.1: pack people from My details that are not enrolled yet, and whether the face models are on this phone (the button needs both, and the switch). */
    val pendingFromDetails: Int = 0, val modelsReady: Boolean = false, val report: DetailsReport? = null,
) { val canEnrolFromDetails get() = pendingFromDetails > 0 && switchOn && masterOn && modelsReady }

/** All the screen's words, pure so a JVM test pins them. Nothing here names anybody. */
object PeopleModel {
    const val TITLE = "People"
    const val ROW_TITLE = "People"
    const val ROW_SUBTITLE = "Recognise people by name"
    const val SWITCH_TITLE = "Recognise people by name"
    const val SWITCH_NOTE = "Face templates stay on this phone, encrypted. Turning this off stops naming at once; removing a person deletes their templates and every note that names them."
    const val ONLINE_NOTE = "A note such as \"Asha is in the photo\" is part of your memory text: with Automatic model privacy a question may send it to your online model. Offline only keeps it on this phone."
    const val NEEDS_MASTER = "This needs \"Use on-device models\" to be on (Model privacy), and the face models downloaded."
    const val EMPTY = "Nobody is enrolled yet. People who are not enrolled are only counted (\"2 people in the photo\")."
    const val ADD_TITLE = "Add person"
    const val ADD_NOTE = "Type a name, then choose 1 to 8 photos where the face is clear. Naming a person here is what enrols them."
    const val CHOOSE = "Choose photos and add"
    const val BUSY = "Working on the photos…"

    fun fromDetailsButton(n: Int) = "Enrol the $n ${if (n == 1) "person" else "people"} from My details"

    /** Plain words for one run: counts only, never a name. */
    fun report(r: DetailsReport): String = buildList {
        add("Enrolled ${r.enrolled}.")
        if (r.skipped > 0) add("${r.skipped} already enrolled.")
        if (r.noFace > 0) add("${r.noFace} had no clear face in their photos.")
        if (r.tooSmall > 0) add("${r.tooSmall} had faces that were too small.")
        if (r.other > 0) add("${r.other} did not work (the face models may not be ready).")
        if (r.remaining > 0) add("${r.remaining} more are left: tap the button again.")
    }.joinToString(" ")

    fun message(m: PeopleMessage): String = when (m) {
        PeopleMessage.ADDED -> "Added. Earlier photos are checked for them over the next while."
        PeopleMessage.REMOVED -> "Removed, with every note that named them."
        PeopleMessage.NO_FACE -> "No clear face was found in those photos. Try photos where the face is large and facing the camera."
        PeopleMessage.FACE_TOO_SMALL -> "The faces in those photos are too small. Use photos where the face is bigger."
        PeopleMessage.TOO_MANY_PHOTOS -> "Choose at most ${FaceEnrolment.MAX_PHOTOS} photos."
        PeopleMessage.NAME_INVALID -> "Enter a name of 1 to ${FaceEnrolment.MAX_NAME} characters."
        PeopleMessage.NAME_TAKEN -> "Someone with that name is already enrolled. Remove them first to replace them."
        PeopleMessage.NO_PHOTOS -> "No photo was chosen."
        PeopleMessage.MODELS_UNAVAILABLE -> "The face models are not ready: turn on \"Use on-device models\" and download them first."
        PeopleMessage.FAILED -> "That did not work. Try again."
    }
}

/** What the screen needs (production: [AndroidPeopleControl]; tests: a fake). */
interface PeopleControl {
    val state: StateFlow<PeopleUiState>
    fun refresh()
    fun setSwitch(on: Boolean)
    fun remove(personId: String)
    /** Saves the owner's relation note for a person (blank clears it). */
    fun setRelation(personId: String, relation: String)
    fun add(name: String, photos: List<Uri>)
    fun dismissMessage()
    /** Enrols the pack's people from My details (one person at a time, off the main thread). */
    fun enrolFromDetails()
}

class AndroidPeopleControl(private val app: Context, private val details: MyDetailsStore = MyDetailsStore(app.applicationContext)) : PeopleControl {
    private val flow = MutableStateFlow(PeopleUiState(switchOn = FaceNames.switchOn(app), masterOn = OnDeviceModels.enabled(app)))
    override val state: StateFlow<PeopleUiState> = flow.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun close() { scope.cancel() }

    override fun refresh() { scope.launch { reload() } }

    private suspend fun reload(message: PeopleMessage? = null, keep: Boolean = false) {
        val rows = FaceVaults.get().people().map { PersonRow(it.id, it.name, it.thumbnail, it.relation) }
        val pending = runCatching { fromDetails().pending() }.getOrDefault(0)
        flow.update { it.copy(switchOn = FaceNames.switchOn(app), masterOn = OnDeviceModels.enabled(app), people = rows, busy = false, message = if (keep) it.message else message, pendingFromDetails = pending, modelsReady = DetectionEngines.faceNamesReady(app)) }
    }

    override fun setSwitch(on: Boolean) { FaceNames.setSwitch(app, on); flow.update { it.copy(switchOn = on) } }   // in force at once: the worker asks before every run

    override fun setRelation(personId: String, relation: String) {
        scope.launch {
            val vault = FaceVaults.get()
            if (vault.people().none { it.id == personId }) return@launch reload()
            val ok = runCatching { vault.setRelation(personId, RelationLookup.clean(relation)) }.getOrDefault(false)     // meta only: the person is never half there
            reload(if (ok) null else PeopleMessage.FAILED)
        }
    }

    override fun remove(personId: String) {
        removalScope.launch {   // not [scope]: leaving the screen must not stop the sweep of the notes
            val vault = FaceVaults.get()
            val person = vault.people().firstOrNull { it.id == personId } ?: return@launch reload()
            val ok = runCatching { FaceNames.removePerson(app, vault, person) }.getOrDefault(false)
            reload(if (ok) PeopleMessage.REMOVED else PeopleMessage.FAILED)
        }
    }

    override fun add(name: String, photos: List<Uri>) {
        flow.update { it.copy(busy = true, message = null) }
        scope.launch {
            val msg = try { enrol(name, photos) } catch (e: DetectionRefused) { PeopleMessage.MODELS_UNAVAILABLE } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { PeopleMessage.FAILED }
            reload(msg)
        }
    }

    private suspend fun enrol(name: String, photos: List<Uri>): PeopleMessage {
        if (!FaceEnrolment.validName(name.trim())) return PeopleMessage.NAME_INVALID
        if (photos.isEmpty()) return PeopleMessage.NO_PHOTOS
        if (photos.size > FaceEnrolment.MAX_PHOTOS) return PeopleMessage.TOO_MANY_PHOTOS
        val vault = FaceVaults.get()
        val token = DetectionTags.token("person", name)
        if (vault.people().any { DetectionTags.token("person", it.name) == token }) return PeopleMessage.NAME_TAKEN   // the note's search token must stay unique to one person
        if (!OnDeviceModels.enabled(app) || !DetectionEngines.faceNamesReady(app)) return PeopleMessage.MODELS_UNAVAILABLE
        val bytes = photos.mapNotNull { u -> runCatching { app.contentResolver.openInputStream(u)?.use { it.readBytes() } }.getOrNull()?.takeIf { it.size <= MAX_PHOTO_BYTES } }
        val engine = DetectionEngines.face(app)
        val r = FaceEnrolment({ rgb, w, h -> engine.faces(rgb, w, h, withEmbeddings = true) }, { rgb, w, h -> engine.embedWhole(rgb, w, h) }).enrol(name, bytes)
        return when (r.status) {
            FaceEnrolment.Status.OK -> { vault.save(r.person!!); PeopleMessage.ADDED }
            FaceEnrolment.Status.NAME_INVALID -> PeopleMessage.NAME_INVALID
            FaceEnrolment.Status.TOO_MANY_PHOTOS -> PeopleMessage.TOO_MANY_PHOTOS
            FaceEnrolment.Status.NO_FACE -> PeopleMessage.NO_FACE
            FaceEnrolment.Status.FACE_TOO_SMALL -> PeopleMessage.FACE_TOO_SMALL
            FaceEnrolment.Status.MODELS_UNAVAILABLE -> PeopleMessage.MODELS_UNAVAILABLE
        }
    }

    private fun fromDetails(): FaceFromDetails {
        val engine = DetectionEngines.face(app)
        val enrolment = FaceEnrolment({ rgb, w, h -> engine.faces(rgb, w, h, withEmbeddings = true) }, { rgb, w, h -> engine.embedWhole(rgb, w, h) })
        return FaceFromDetails(details, FaceVaults.get()) { name, photos -> enrolment.enrolFromCrops(name, photos) }
    }

    override fun enrolFromDetails() {
        flow.update { it.copy(busy = true, message = null, report = null) }
        scope.launch {
            val r = try {
                if (!OnDeviceModels.enabled(app) || !DetectionEngines.faceNamesReady(app)) null
                else fromDetails().run().let { DetailsReport(it.enrolled, it.skipped, it.noFace, it.tooSmall, it.other, it.remaining) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
            reload(if (r == null) PeopleMessage.MODELS_UNAVAILABLE else null)
            flow.update { it.copy(report = r) }
        }
    }

    override fun dismissMessage() { flow.update { it.copy(message = null) } }

    private companion object {
        const val MAX_PHOTO_BYTES = 25_000_000
        /** App-lifetime scope for removals (the screen's [scope] is cancelled when it closes). */
        val removalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

@Composable
fun PeopleRoute(control: PeopleControl, back: () -> Unit, scan: DetectionProgress? = null, openPhotos: (String) -> Unit = {}) {
    val state by control.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { control.refresh() }
    androidx.compose.runtime.DisposableEffect(control) { onDispose { (control as? AndroidPeopleControl)?.close() } }
    var pendingName by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris -> control.add(pendingName, uris) }
    PeopleScreen(state, back, control::setSwitch, control::remove, control::enrolFromDetails, { name -> pendingName = name; picker.launch("image/*") }, scan, openPhotos, control::setRelation)
}

@Composable
fun PeopleScreen(state: PeopleUiState, back: () -> Unit, onSwitch: (Boolean) -> Unit, onRemove: (String) -> Unit, onEnrolFromDetails: () -> Unit, onChoosePhotos: (name: String) -> Unit, scan: DetectionProgress? = null, onOpenPerson: (String) -> Unit = {}, onSetRelation: (String, String) -> Unit = { _, _ -> }) {
    var name by remember { mutableStateOf("") }
    var cardId by remember { mutableStateOf<String?>(null) }   // the person whose contact card is open
    state.people.firstOrNull { it.id == cardId }?.let { p -> ContactCardDialog(p, { onSetRelation(p.id, it) }, { cardId = null; onOpenPerson(p.id) }, { cardId = null }) }
    SettingsPage(PeopleModel.TITLE, back, tag = "people_settings") {
        item {
            SettingsCard {
                SwitchRow(PeopleModel.SWITCH_TITLE, PeopleModel.SWITCH_NOTE, state.switchOn, onSwitch, tag = "people_switch")
                NoticeText(PeopleModel.ONLINE_NOTE, tag = "people_online_note")
                if (!state.masterOn) NoticeText(PeopleModel.NEEDS_MASTER, tag = "people_needs_master")
                ScanProgressRow("Faces", scan, scan?.faces ?: ModelLine(false, 0), tag = "people_scan", found = "photos with people")
                com.rokid.context.phone.ui.settings.NamesProgressRow(scan, tag = "people_names")
            }
        }
        item {
            SettingsCard {
                if (state.people.isEmpty()) NoticeText(PeopleModel.EMPTY, tag = "people_empty")
                state.people.forEachIndexed { i, p ->
                    Row(Modifier.clickable { cardId = p.id }.testTag("person_open_$i"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val image = remember(p.id, p.thumbnail) { p.thumbnail?.let { b -> runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull() } }
                        if (image != null) Image(image, contentDescription = null, modifier = Modifier.size(48.dp))
                        Text(p.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        p.relation?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("person_relation_$i")) }
                        SecondaryAction("Remove", { onRemove(p.id) }, tag = "person_remove_$i")
                    }
                }
            }
        }
        if (state.canEnrolFromDetails || state.report != null) item {
            SettingsCard {
                if (state.canEnrolFromDetails) PrimaryAction(PeopleModel.fromDetailsButton(state.pendingFromDetails), onEnrolFromDetails, tag = "people_from_details", enabled = !state.busy)
                state.report?.let { NoticeText(PeopleModel.report(it), tag = "people_report") }
            }
        }
        item {
            SettingsCard {
                Text(PeopleModel.ADD_TITLE, style = MaterialTheme.typography.titleMedium)
                NoticeText(PeopleModel.ADD_NOTE, tag = "people_add_note")
                TextFieldRow("Name", name, { name = it }, tag = "person_name", placeholder = "Asha")
                PrimaryAction(PeopleModel.CHOOSE, { onChoosePhotos(name) }, tag = "person_add", enabled = !state.busy)
                if (state.busy) NoticeText(PeopleModel.BUSY, tag = "people_busy")
                state.message?.let { NoticeText(PeopleModel.message(it), error = it != PeopleMessage.ADDED && it != PeopleMessage.REMOVED, tag = "people_message") }
            }
        }
    }
}
