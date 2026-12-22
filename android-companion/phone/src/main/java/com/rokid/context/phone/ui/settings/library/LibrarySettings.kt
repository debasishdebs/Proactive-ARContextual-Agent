package com.rokid.context.phone.ui.settings.library

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.rokid.context.phone.ui.settings.ChoiceRow
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.PrimaryAction
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SettingsPage
import com.rokid.context.phone.ui.settings.TextFieldRow
import com.rokid.context.phone.ui.settings.people.PeopleModel
import com.rokid.context.work.library.LibraryObject
import com.rokid.context.work.library.ObjectLibrary
import com.rokid.context.work.library.ObjectRefusal

/**
 * Settings > Library (v1.32): one place for what the owner wants the app to know. People, Vehicles and Places list what is already kept and open the screen that manages it (lambdas: the route navigates); Objects is the
 * new part, an organised collection of the owner's own objects with positive ("Looks like this") and negative ("Not this") photos. Later: tagging objects in photos, automatic matching, an Ask boost and capture from the glasses.
 * The route wires the photo picker through [pickPhotos] (this file never touches a Context).
 */
@Composable
fun LibraryRoute(control: LibraryControl, back: () -> Unit, openPeople: () -> Unit, openVehicles: () -> Unit, openPlaceGuide: () -> Unit, pickPhotos: (id: String, positive: Boolean) -> Unit) {
    val state by control.state.collectAsStateWithLifecycle()
    DisposableEffect(control) { onDispose { (control as? AndroidLibraryControl)?.close() } }
    LibraryScreen(
        state, back, openPeople, openVehicles, openPlaceGuide, control::add, control::update, control::delete, pickPhotos, control::removePhoto, control::photo, control::dismissMessage, control::createdShown,
    )
}

@Composable
fun LibraryScreen(
    state: LibraryUiState, back: () -> Unit, onOpenPeople: () -> Unit, onOpenVehicles: () -> Unit, onOpenPlaceGuide: () -> Unit,
    onAdd: (name: String, category: String, notes: String) -> Unit, onUpdate: (id: String, name: String, category: String, notes: String) -> Unit, onDelete: (String) -> Unit,
    onPickPhotos: (id: String, positive: Boolean) -> Unit, onRemovePhoto: (id: String, positive: Boolean, n: Int) -> Unit, loadPhoto: suspend (id: String, positive: Boolean, n: Int) -> ByteArray?,
    onDismiss: () -> Unit, onCreatedShown: () -> Unit, initialTab: Int = 0,
) {
    var tab by rememberSaveable { mutableIntStateOf(initialTab) }
    var view by remember { mutableStateOf<ObjectsView>(ObjectsView.Listing) }   // not saved: it names an object
    val inside = tab == OBJECTS_TAB && view != ObjectsView.Listing
    BackHandler(enabled = inside) { view = ObjectsView.Listing }
    LaunchedEffect(state.created) { state.created?.let { view = ObjectsView.Detail(it); onCreatedShown() } }
    SettingsPage(LibraryModel.TITLE, { if (inside) view = ObjectsView.Listing else back() }, tag = "library_settings") {
        item {
            TabRow(selectedTabIndex = tab) {
                LibraryModel.TABS.forEachIndexed { i, label -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) }, modifier = Modifier.testTag("library_tab_$i")) }
            }
        }
        when (tab) {
            0 -> peopleTab(state, onOpenPeople)
            1 -> vehiclesTab(state, onOpenVehicles)
            2 -> placesTab(state, onOpenPlaceGuide)
            else -> objectsTab(state, view, { view = it }, onAdd, onUpdate, onDelete, onPickPhotos, onRemovePhoto, loadPhoto, onDismiss)
        }
    }
}

private const val OBJECTS_TAB = 3

private sealed class ObjectsView { object Listing : ObjectsView(); object Adding : ObjectsView(); data class Detail(val id: String) : ObjectsView() }

private fun LazyListScope.peopleTab(state: LibraryUiState, onOpenPeople: () -> Unit) {
    item {
        SettingsCard {
            when {
                state.loading -> NoticeText("Loading…", tag = "library_loading")
                state.peopleBlocked -> NoticeText(LibraryModel.PEOPLE_UNREADABLE, error = true, tag = "library_people_unreadable")
                else -> {
                    if (state.peopleUnreadable > 0) NoticeText(PeopleModel.unreadable(state.peopleUnreadable), error = true, tag = "library_people_unreadable")
                    NoticeText(LibraryModel.count("People", state.people.size), tag = "library_people_count")
                    if (state.people.isEmpty()) NoticeText(LibraryModel.PEOPLE_EMPTY, tag = "library_people_empty")
                    state.people.forEachIndexed { i, p ->
                        Row(Modifier.fillMaxWidth().clickable(onClick = onOpenPeople).testTag("library_person_$i"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            val image by produceState<ImageBitmap?>(null, p.thumbnail) {   // decoded off the main thread, one row at a time
                                value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { p.thumbnail?.let { b -> runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull() } }
                            }
                            image?.let { Image(it, contentDescription = null, modifier = Modifier.size(48.dp)) }
                            Text(p.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                            p.relation?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("library_person_relation_$i")) }
                        }
                    }
                    PrimaryAction(LibraryModel.ADD_PERSON, onOpenPeople, tag = "library_add_person")
                    SecondaryAction(LibraryModel.MANAGE_PEOPLE, onOpenPeople, tag = "library_manage_people")
                }
            }
        }
    }
}

private fun LazyListScope.vehiclesTab(state: LibraryUiState, onOpenVehicles: () -> Unit) {
    item {
        SettingsCard {
            if (state.loading) { NoticeText("Loading…", tag = "library_loading"); return@SettingsCard }
            NoticeText(LibraryModel.count("Vehicles", state.vehicles.size), tag = "library_vehicles_count")
            if (state.vehicles.isEmpty()) NoticeText(LibraryModel.VEHICLES_EMPTY, tag = "library_vehicles_empty")
            state.vehicles.forEachIndexed { i, v ->
                Row(Modifier.fillMaxWidth().clickable(onClick = onOpenVehicles).testTag("library_vehicle_$i"), verticalAlignment = Alignment.CenterVertically) {
                    Text(LibraryModel.vehicleName(v.kind, i + 1), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                }
            }
            NoticeText(LibraryModel.VEHICLES_NOTE, tag = "library_vehicles_note")
            PrimaryAction(LibraryModel.ADD_VEHICLE, onOpenVehicles, tag = "library_add_vehicle")
            SecondaryAction(LibraryModel.MANAGE_VEHICLES, onOpenVehicles, tag = "library_manage_vehicles")
        }
    }
}

private fun LazyListScope.placesTab(state: LibraryUiState, onOpenPlaceGuide: () -> Unit) {
    item {
        SettingsCard {
            if (state.loading) { NoticeText("Loading…", tag = "library_loading"); return@SettingsCard }
            NoticeText(LibraryModel.count("Places", state.places.size), tag = "library_places_count")
            if (state.places.isEmpty()) NoticeText(LibraryModel.PLACES_EMPTY, tag = "library_places_empty")
            state.places.forEachIndexed { i, name ->
                Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenPlaceGuide).testTag("library_place_$i"))
            }
            PrimaryAction(LibraryModel.OPEN_PLACE_GUIDE, onOpenPlaceGuide, tag = "library_open_place_guide")
        }
    }
}

private fun LazyListScope.objectsTab(
    state: LibraryUiState, view: ObjectsView, setView: (ObjectsView) -> Unit, onAdd: (String, String, String) -> Unit, onUpdate: (String, String, String, String) -> Unit, onDelete: (String) -> Unit,
    onPickPhotos: (String, Boolean) -> Unit, onRemovePhoto: (String, Boolean, Int) -> Unit, loadPhoto: suspend (String, Boolean, Int) -> ByteArray?, onDismiss: () -> Unit,
) {
    item {
        SettingsCard {
            state.message?.let { NoticeText(it, error = state.messageIsError, tag = "library_message") }
            NoticeText(LibraryModel.OBJECTS_NOTE, tag = "library_objects_note")
        }
    }
    when (view) {
        ObjectsView.Listing -> objectList(state, { setView(ObjectsView.Adding) }, { setView(ObjectsView.Detail(it)) }, onDelete)
        ObjectsView.Adding -> item {
            SettingsCard {
                ObjectForm(key = "new", name = "", category = null, notes = "", submit = LibraryModel.ADD_OBJECT, busy = state.busy, tag = "object_new", onSubmit = onAdd, onCancel = { setView(ObjectsView.Listing) })
            }
        }
        is ObjectsView.Detail -> objectDetail(state, state.objects.firstOrNull { it.id == view.id }, { setView(ObjectsView.Listing) }, onUpdate, onDelete, onPickPhotos, onRemovePhoto, loadPhoto)
    }
}

private fun LazyListScope.objectList(state: LibraryUiState, onAdd: () -> Unit, onOpen: (String) -> Unit, onDelete: (String) -> Unit) {
    item {
        SettingsCard {
            when {
                state.loading -> NoticeText("Loading…", tag = "library_loading")
                !state.objectsReadable -> NoticeText(LibraryModel.OBJECTS_UNREADABLE_LIST, error = true, tag = "library_objects_unreadable")
                else -> {
                    NoticeText(LibraryModel.count("Objects", state.objects.size), tag = "library_objects_count")
                    if (state.objects.isEmpty() && state.unreadableObjects.isEmpty()) NoticeText(LibraryModel.OBJECTS_EMPTY, tag = "library_objects_empty")
                    state.objects.forEachIndexed { i, o ->
                        androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().clickable { onOpen(o.id) }.testTag("object_row_$i")) {
                            Text(o.name, style = MaterialTheme.typography.titleMedium)
                            Text(LibraryModel.objectLine(o), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("object_line_$i"))
                        }
                    }
                    state.unreadableObjects.forEachIndexed { i, id ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(LibraryModel.UNREADABLE_OBJECT, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).testTag("object_unreadable_$i"))
                            SecondaryAction(LibraryModel.REMOVE, { onDelete(id) }, tag = "object_unreadable_remove_$i", enabled = !state.busy)
                        }
                    }
                    if (state.hiddenFiles > 0) NoticeText(LibraryModel.HIDDEN_FILES, tag = "library_objects_hidden")
                }
            }
            if (!state.loading && state.objectsReadable) PrimaryAction(LibraryModel.ADD_OBJECT, onAdd, tag = "object_add", enabled = !state.busy)
        }
    }
}

private fun LazyListScope.objectDetail(
    state: LibraryUiState, o: LibraryObject?, close: () -> Unit, onUpdate: (String, String, String, String) -> Unit, onDelete: (String) -> Unit,
    onPickPhotos: (String, Boolean) -> Unit, onRemovePhoto: (String, Boolean, Int) -> Unit, loadPhoto: suspend (String, Boolean, Int) -> ByteArray?,
) {
    if (o == null) { item { SettingsCard { NoticeText(LibraryModel.refusal(ObjectRefusal.MISSING), tag = "object_missing"); SecondaryAction("Back", close, tag = "object_missing_back") } }; return }
    item {
        SettingsCard {
            ObjectForm(key = o.id, name = o.name, category = o.category, notes = o.notes, submit = LibraryModel.SAVE, busy = state.busy, tag = "object_edit", onSubmit = { n, c, no -> onUpdate(o.id, n, c, no) }, onCancel = close)
        }
    }
    item { PhotoSection(o, true, state.busy, onPickPhotos, onRemovePhoto, loadPhoto) }
    item { PhotoSection(o, false, state.busy, onPickPhotos, onRemovePhoto, loadPhoto) }
    item { DeleteObject(o, state.busy, onDelete, close) }
}

/** The object's fields. [category] null = nothing chosen yet. The text typed here is held in plain `remember` (never saved state). */
@Composable
private fun ObjectForm(key: String, name: String, category: String?, notes: String, submit: String, busy: Boolean, tag: String, onSubmit: (String, String, String) -> Unit, onCancel: () -> Unit) {
    val presets = ObjectLibrary.PRESET_CATEGORIES
    var n by remember(key) { mutableStateOf(name) }
    var choice by remember(key) { mutableIntStateOf(if (category == null) 0 else presets.indexOfFirst { it.equals(category, ignoreCase = true) }.let { if (it >= 0) it else presets.size }) }
    var custom by remember(key) { mutableStateOf(if (category != null && presets.none { it.equals(category, ignoreCase = true) }) category else "") }
    var no by remember(key) { mutableStateOf(notes) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val resolved = if (choice < presets.size) presets[choice] else custom
    TextFieldRow(LibraryModel.NAME_LABEL, n, { n = it; error = null }, "${tag}_name", supporting = "${n.trim().length}/${ObjectLibrary.MAX_NAME}")
    ChoiceRow(LibraryModel.CATEGORY_LABEL, presets + LibraryModel.CUSTOM_CATEGORY, choice, { choice = it; error = null }, "${tag}_category")
    if (choice >= presets.size) TextFieldRow(LibraryModel.CUSTOM_LABEL, custom, { custom = it; error = null }, "${tag}_custom", supporting = "${custom.trim().length}/${ObjectLibrary.MAX_CATEGORY}")
    TextFieldRow(LibraryModel.NOTES_LABEL, no, { no = it; error = null }, "${tag}_notes", singleLine = false, supporting = "${no.trim().length}/${ObjectLibrary.MAX_NOTES}")
    error?.let { NoticeText(it, error = true, tag = "${tag}_error") }
    PrimaryAction(submit, {
        error = when {
            ObjectLibrary.cleanName(n) == null -> LibraryModel.refusal(ObjectRefusal.NAME)
            ObjectLibrary.cleanCategory(resolved) == null -> LibraryModel.refusal(ObjectRefusal.CATEGORY)
            ObjectLibrary.cleanNotes(no) == null -> LibraryModel.refusal(ObjectRefusal.NOTES)
            else -> null
        }
        if (error == null) onSubmit(n.trim(), resolved.trim(), no.trim())
    }, tag = "${tag}_submit", enabled = !busy)
    SecondaryAction(LibraryModel.CANCEL, onCancel, tag = "${tag}_cancel")
}

@Composable
private fun PhotoSection(o: LibraryObject, positive: Boolean, busy: Boolean, onPick: (String, Boolean) -> Unit, onRemove: (String, Boolean, Int) -> Unit, load: suspend (String, Boolean, Int) -> ByteArray?) {
    val numbers = if (positive) o.positiveNumbers else o.negativeNumbers
    val side = if (positive) "pos" else "neg"
    SettingsCard {
        Text(if (positive) LibraryModel.POSITIVE else LibraryModel.NEGATIVE, style = MaterialTheme.typography.titleMedium)
        NoticeText("${numbers.size} of ${ObjectLibrary.MAX_PHOTOS_PER_SIDE}", tag = "object_${side}_count")
        numbers.forEach { n ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Thumb(o.id, positive, n, load)
                SecondaryAction(LibraryModel.REMOVE, { onRemove(o.id, positive, n) }, tag = "object_${side}_remove_$n", enabled = !busy)
            }
        }
        SecondaryAction(if (positive) LibraryModel.ADD_POSITIVE_PHOTOS else LibraryModel.ADD_NEGATIVE_PHOTOS, { onPick(o.id, positive) }, tag = "object_add_${if (positive) "positive" else "negative"}", enabled = !busy)
    }
}

/** One stored photo, decoded off the main thread; a photo that cannot be read says so in words. */
@Composable
private fun Thumb(id: String, positive: Boolean, n: Int, load: suspend (String, Boolean, Int) -> ByteArray?) {
    val image by produceState<ImageBitmap?>(null, id, positive, n) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { load(id, positive, n)?.let { b -> runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull() } }
    }
    val tag = "object_${if (positive) "pos" else "neg"}_photo_$n"
    image?.let { Image(it, contentDescription = null, modifier = Modifier.size(72.dp).testTag(tag)) } ?: Text(LibraryModel.PHOTO_GONE, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(160.dp).testTag("${tag}_missing"))
}

@Composable
private fun DeleteObject(o: LibraryObject, busy: Boolean, onDelete: (String) -> Unit, close: () -> Unit) {
    var confirm by remember(o.id) { mutableStateOf(false) }
    SettingsCard { SecondaryAction(LibraryModel.DELETE_OBJECT, { confirm = true }, tag = "object_delete", enabled = !busy) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false }, modifier = Modifier.testTag("object_delete_dialog"),
        title = { Text(LibraryModel.DELETE_TITLE) }, text = { Text(LibraryModel.DELETE_TEXT) },
        confirmButton = { TextButton({ confirm = false; onDelete(o.id); close() }, Modifier.testTag("object_delete_confirm")) { Text(LibraryModel.DELETE_CONFIRM) } },
        dismissButton = { TextButton({ confirm = false }, Modifier.testTag("object_delete_cancel")) { Text(LibraryModel.CANCEL) } },
    )
}
