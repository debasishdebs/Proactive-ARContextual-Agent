package com.rokid.context.phone.ui.settings.place

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rokid.context.memory.place.CardDelivery
import com.rokid.context.memory.db.CardLabel
import com.rokid.context.memory.db.PlaceCardLogEntity
import com.rokid.context.work.frames.place.LabelSummary
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What the history list needs from the card history and the glasses path (production: [com.rokid.context.phone.place.AndroidPlaceGuideControl]; tests: fakes). */
interface PlaceHistoryControl {
    /** Emits whenever the stored history changed (and once on subscribe): the screen re-reads then, no polling. */
    val changes: kotlinx.coroutines.flow.Flow<Unit> get() = kotlinx.coroutines.flow.emptyFlow()
    /** The Developer flag of the history (default OFF in production): off = the list shows one line and "Show on glasses again" is disabled. */
    val historyOn: Boolean get() = true
    /** Newest first, at most 500. */
    suspend fun rows(): List<PlaceCardLogEntity>
    /** The card line, re-read from the pack or the pin by place id; null = the place is no longer in the pack. */
    suspend fun line(row: PlaceCardLogEntity): String?
    /** B2: the credit of the reference photo stored for a place this row cites ("Reference photo: author, licence, Wikimedia Commons"); null = no photo. */
    suspend fun credit(row: PlaceCardLogEntity): String? = null
    /** The photo file of a LIVE frame (for the thumbnail); null = no photo (gone, or never linked). */
    suspend fun photoPath(frameId: String): String?
    suspend fun delete(id: String): Boolean
    /** B3: the owner's one-tap label (`RIGHT`, `WRONG`, `NOT_A_PLACE`; null clears it). False = the row is gone or the label is unknown. */
    suspend fun setLabel(id: String, label: String?): Boolean = false
    /** B3: counts for the "Labelled: ..." line; null = this build has none. */
    suspend fun labelSummary(): LabelSummary? = null
    /** Why "Show on glasses again" is off for [row] right now (null = allowed). Reads the switch, the zone state and the link. */
    fun showAgainBlock(row: PlaceCardLogEntity): String?
    /** Publishes a copy of the card (a user act: a new card id and a new history row of the same kind). False = nothing was shown. */
    suspend fun showAgain(row: PlaceCardLogEntity): Boolean
}

/** One history row as the list shows it. */
data class PlaceHistoryRowUi(
    val id: String, val title: String, val atMs: Long, val kind: String, val delivery: String, val placeId: String,
    val members: List<String>, val frameId: String?, val photoGone: Boolean, val confPct: Int?, val label: String? = null,
) {
    val kindText: String get() = PlaceHistoryModel.kindLabel(kind)
    val deliveryText: String get() = PlaceHistoryModel.deliveryLabel(delivery)
}

fun PlaceCardLogEntity.toUi() = PlaceHistoryRowUi(id, title, at, kind, delivery, placeId, members?.split(',')?.filter { it.isNotEmpty() }.orEmpty(), frameId, photoGone == 1, confPct, label)

/** The detail of one row: the line (null = place gone), the live photo, and the reason "Show on glasses again" is off. */
data class PlaceHistoryDetail(val row: PlaceHistoryRowUi, val line: String?, val photoPath: String?, val showAgainBlock: String?, val message: String? = null, /** B2: the credit line of the stored reference photo of the cited place (author, licence, Wikimedia Commons); null = none. */ val credit: String? = null, val busy: Boolean = false)

/** What "Show on glasses again" depends on, read by the control at the time of the tap. */
data class ShowAgainEnv(val placeGuideOn: Boolean, val zoneBlocked: Boolean, val glassesConnected: Boolean)

object PlaceHistoryModel {
    /** The credit of a place photo, kept small: the author and licence the file page names, then where it comes from. */
    fun creditLine(author: String?, licence: String?): String =
        "Reference photo: " + listOfNotNull(author?.takeIf { it.isNotBlank() }, licence?.takeIf { it.isNotBlank() }, "Wikimedia Commons").joinToString(", ")
    const val OFF_LINE = "Card history is off"
    const val EMPTY = "No place cards yet"
    const val SECTION = "Recent place cards"
    const val NOTE = "Every place card is kept here on this phone, also when the glasses screen was off. Forgetting its photo, a range Forget, Delete all and deleting its pin remove the rows. Not in any backup or export."
    const val GONE_LINE = "This place is no longer in your pack"
    const val PHOTO_GONE = "Photo gone"
    const val PAGE = 20

    /** B3: the three one-tap labels in the order they are shown, with their button text. */
    val LABELS: List<Pair<String, String>> = listOf(CardLabel.RIGHT to "Right", CardLabel.WRONG to "Wrong", CardLabel.NOT_A_PLACE to "Not a place")
    /** The counts-only progress line of the labels. */
    fun labelSummaryLine(s: LabelSummary): String = "Labelled: ${s.right} right, ${s.wrong} wrong, ${s.notPlace} not a place; attempts shown: ${s.shown}"
    /** Tapping the label a row already has clears it; any other tap sets it. */
    fun nextLabel(current: String?, tapped: String): String? = if (current == tapped) null else tapped

    fun kindLabel(kind: String): String = when (kind) {
        "PHOTO" -> "photo match"
        "PIN" -> "your pin"
        "PIN_CLUSTER" -> "several pins"
        "NEARBY" -> "nearby · not checked"
        "MAYBE" -> "maybe · offline guess"
        "TEXT" -> "sign read"
        "POSSIBLE" -> "possible · not shown"
        "IMAGE" -> "photo match · on the phone"
        "NO_MATCH" -> "no place found"
        else -> "place card"
    }

    fun deliveryLabel(state: String): String = when (state) {
        CardDelivery.PENDING -> "waiting to be sent"
        CardDelivery.SENT -> "sent to glasses"
        CardDelivery.NOT_SENT_LINK -> "not sent: glasses not connected"
        CardDelivery.NOT_SENT_HOST -> "not sent: Nexus shows the HUD"
        CardDelivery.NOT_SENT_ZONE -> "not sent: pause zone"
        CardDelivery.NOT_SENT_POSSIBLE -> "possible · not shown"
        CardDelivery.NOT_SENT_LATE -> "too late for the glasses"
        CardDelivery.NOT_SENT_BUSY -> "not sent: another message was showing"
        CardDelivery.HELD_NOT_CONFIRMED -> "Not sent to glasses: the photo did not confirm it"
        CardDelivery.HELD_NO_REFERENCE -> "Not sent to glasses: no reference photo to compare"
        CardDelivery.HELD_DATA_SAVER -> "Not sent to glasses: Data saver blocked the online check"
        CardDelivery.HELD_OFFLINE_NO_MODEL -> "Not sent to glasses: offline and no offline photo model"
        CardDelivery.HELD_ONLINE_ONLY_NO_NETWORK -> "Not sent to glasses: no network (Online only)"
        CardDelivery.HELD_CALL_FAILED -> "Not sent to glasses: the online check failed"
        CardDelivery.HELD_NOT_ADMITTED -> "Not sent to glasses: the phone paused the check (heat, battery or network)"
        CardDelivery.HELD_LOW_BATTERY -> "Not sent to glasses: battery limit (phone or glasses) or Battery Saver"
        CardDelivery.HELD_HEAT -> "Not sent to glasses: the phone reported it was warm"
        CardDelivery.HELD_NO_NETWORK -> "Not sent to glasses: the network was not ready"
        else -> "unknown"
    }

    /** "d MMM HH:mm" in the phone's zone. */
    fun timeLabel(atMs: Long, zone: ZoneId = ZoneId.systemDefault()): String = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.getDefault()).format(Instant.ofEpochMilli(atMs).atZone(zone))

    /** The row's line under its title: kind, then delivery (once, when they say the same). */
    fun summary(r: PlaceHistoryRowUi): String = if (r.kindText == r.deliveryText) r.kindText else "${r.kindText} · ${r.deliveryText}"

    /**
     * Why "Show on glasses again" is off (null = on): Place Guide is off, a zone is approached or active, the glasses are not connected, a photo match whose photo is gone, or a possible match (never shown as a card).
     * The place being gone from the pack is checked by the caller (the line is read).
     */
    fun showAgainBlock(kind: String, frameId: String?, photoGone: Boolean, env: ShowAgainEnv): String? = when {
        !env.placeGuideOn -> "Place Guide is off"
        env.zoneBlocked -> "A pause zone is active or near"
        !env.glassesConnected -> "The glasses are not connected"
        kind == "POSSIBLE" -> "This was only a possible match"
        kind == "NO_MATCH" -> "No place was found for this photo"
        (kind == "PHOTO" || kind == "IMAGE") && (frameId == null || photoGone) -> "The photo is gone"
        else -> null
    }
}

/** The "Recent place cards" section of the Place Guide screen. */
fun LazyListScope.placeHistoryItems(rows: List<PlaceHistoryRowUi>, shown: Int, zone: ZoneId, onOpen: (String) -> Unit, onMore: () -> Unit, historyOn: Boolean = true, summary: LabelSummary? = null, onLabel: (String, String?) -> Unit = { _, _ -> }) {
    if (!historyOn) {
        item(key = "place_history_head") { SettingsCard { NoticeText(PlaceHistoryModel.OFF_LINE, tag = "place_history_off") } }
        return
    }
    item(key = "place_history_head") {
        SettingsCard {
            Text(PlaceHistoryModel.SECTION, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("place_history_title"))
            NoticeText(PlaceHistoryModel.NOTE, tag = "place_history_note")
            summary?.let { NoticeText(PlaceHistoryModel.labelSummaryLine(it), tag = "place_history_label_summary") }
            if (rows.isEmpty()) NoticeText(PlaceHistoryModel.EMPTY, tag = "place_history_empty")
        }
    }
    rows.take(shown).forEach { r ->
        item(key = "place_history_${r.id}") {
            SettingsCard {
                Column(Modifier.fillMaxWidth().clickable { onOpen(r.id) }.testTag("place_history_row_${r.id}"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(r.title, style = MaterialTheme.typography.titleSmall)
                    NoticeText("${PlaceHistoryModel.timeLabel(r.atMs, zone)} · ${PlaceHistoryModel.summary(r)}", tag = "place_history_meta_${r.id}")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    PlaceHistoryModel.LABELS.forEach { (key, text) ->
                        val on = r.label == key
                        TextButton({ onLabel(r.id, PlaceHistoryModel.nextLabel(r.label, key)) }, Modifier.testTag("place_history_label_${key.lowercase()}_${r.id}")) {
                            Text(if (on) "$text \u2713" else text, style = if (on) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
    if (rows.size > shown) item(key = "place_history_more") { SettingsCard { SecondaryAction("Show more", onMore, tag = "place_history_more") } }
}

/** The detail of one card: its line, the live photo, and the actions. */
@Composable
fun PlaceHistoryDetailDialog(d: PlaceHistoryDetail, zone: ZoneId, onClose: () -> Unit, onShowAgain: () -> Unit, onDelete: () -> Unit, onOpenMoment: ((String) -> Unit)?) {
    val r = d.row
    AlertDialog(
        onDismissRequest = onClose, modifier = Modifier.testTag("place_history_detail"),
        title = { Text(r.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                NoticeText("${PlaceHistoryModel.timeLabel(r.atMs, zone)} · ${PlaceHistoryModel.summary(r)}", tag = "place_history_detail_meta")
                NoticeText(d.line ?: PlaceHistoryModel.GONE_LINE, tag = "place_history_detail_line")
                d.credit?.let { NoticeText(it, tag = "place_history_detail_credit") }
                r.confPct?.let { NoticeText("Confidence about $it %", tag = "place_history_detail_conf") }
                if (d.photoPath != null) com.rokid.context.core.ui.components.FrameThumb(d.photoPath, Modifier.testTag("place_history_detail_photo"), size = 96.dp)
                else if (r.photoGone) NoticeText(PlaceHistoryModel.PHOTO_GONE, tag = "place_history_detail_photo_gone")
                d.showAgainBlock?.let { NoticeText(it, error = true, tag = "place_history_detail_block") }
                d.message?.let { NoticeText(it, tag = "place_history_detail_message") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onOpenMoment != null && d.photoPath != null && r.frameId != null) SecondaryAction("Open Moment", { onOpenMoment(r.frameId) }, tag = "place_history_open_moment")
                }
                SecondaryAction("Show on glasses again", onShowAgain, tag = "place_history_show_again", enabled = d.showAgainBlock == null && d.line != null && !d.busy)
                SecondaryAction("Delete from history", onDelete, tag = "place_history_delete")
            }
        },
        confirmButton = { TextButton(onClose, Modifier.testTag("place_history_close")) { Text("Close") } },
    )
}
