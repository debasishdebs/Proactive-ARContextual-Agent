package com.rokid.context.phone.ui.settings.people

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.PrimaryAction
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.TextFieldRow
import com.rokid.context.work.mydetails.RelationLookup

/** The contact card's words (v1.16). Nothing here names anybody. */
object ContactCardModel {
    const val RELATION_LABEL = "Relation"
    const val RELATION_HINT = "Used when you ask questions (for example \'my wife\'). Kept encrypted on this phone; it can be included in a question sent to your online model unless Model privacy is Offline only. Removing the person deletes it."
    const val SAVE = "Save"
    const val SHOW_MOMENTS = "Show their moments"
    const val CLEAR_OLD_NOTES = "Clear old notes"
    const val ADD_REFERENCES = "Add reference photos"
    const val REFERENCES_HINT = "More photos of their face make the name more reliable. Their earlier photos are checked again afterwards."
    fun references(n: Int) = "$n reference photo${if (n == 1) "" else "s"}"
    const val CLOSE = "Close"
}

/** A person's contact card: big photo, name, the owner's relation note and the way to their photos. [onSave] gets the typed text (the control cleans it); saving closes the card. */
@Composable
fun ContactCardDialog(person: PersonRow, onSave: (String) -> Unit, onShowMoments: () -> Unit, onDismiss: () -> Unit, onAddReferences: () -> Unit = {}, busy: Boolean = false, note: String? = null, onClearOldNotes: () -> Unit = {}) {
    var relation by remember(person.id) { mutableStateOf(person.relation.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("contact_card"),
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("contact_close")) { Text(ContactCardModel.CLOSE) } },
        title = { Text(person.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("contact_name")) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val image = remember(person.id, person.thumbnail) { person.thumbnail?.let { b -> runCatching { BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() }.getOrNull() } }
                if (image != null) Image(image, contentDescription = null, modifier = Modifier.size(160.dp).testTag("contact_photo"))
                Text(ContactCardModel.references(person.references), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("contact_references"))
                TextFieldRow(ContactCardModel.RELATION_LABEL, relation, { relation = it.take(RelationLookup.MAX_CHARS) }, tag = "contact_relation", placeholder = "sister", supporting = ContactCardModel.RELATION_HINT)
                PrimaryAction(ContactCardModel.SAVE, { onSave(relation); onDismiss() }, tag = "contact_save")
                SecondaryAction(ContactCardModel.SHOW_MOMENTS, onShowMoments, tag = "contact_moments")
                SecondaryAction(ContactCardModel.ADD_REFERENCES, onAddReferences, tag = "contact_add_references", enabled = !busy)
                if (person.sweepPending) SecondaryAction(ContactCardModel.CLEAR_OLD_NOTES, onClearOldNotes, tag = "contact_clear_notes", enabled = !busy)
                NoticeText(if (busy) PeopleModel.BUSY else note ?: ContactCardModel.REFERENCES_HINT, tag = "contact_references_note")
            }
        },
    )
}
