package com.rokid.context.phone.health

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.health.connect.client.PermissionController
import com.rokid.context.phone.ui.settings.NoticeText
import com.rokid.context.phone.ui.settings.SecondaryAction
import com.rokid.context.phone.ui.settings.SettingsCard
import com.rokid.context.phone.ui.settings.SwitchRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** What the card shows; pure so a test can render every state. */
data class HealthLabelsUi(val availability: HealthAvailability, val granted: Boolean, val enabled: Boolean, val lastStatus: SyncStatus?, val lastAtMs: Long, val days: Int, val stepMinutes: Int, val sessions: Int, val storedDays: Int = 0, val firstDay: String? = null, val lastDay: String? = null) {
    private val stored: String get() = if (storedDays > 0) "Stored on this phone: $storedDays days ($firstDay to $lastDay). " else ""
    val statusLine: String get() = when {
        availability == HealthAvailability.NOT_INSTALLED -> "Health Connect is not installed on this phone."
        availability == HealthAvailability.UPDATE_REQUIRED -> "Health Connect needs an update."
        availability == HealthAvailability.UNSUPPORTED -> "Health Connect is not supported on this phone."
        !granted -> "Not allowed yet: tap Allow, then choose Steps and Exercise."
        lastStatus == null -> "${stored}Allowed. Nothing read yet."
        lastStatus == SyncStatus.OK -> "${stored}Last read ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(lastAtMs))} covered $days days: $stepMinutes minutes with steps, $sessions walks or runs."
        lastStatus == SyncStatus.NO_PERMISSION -> "Permission was removed in Health Connect."
        lastStatus == SyncStatus.NOT_AVAILABLE -> "Health Connect was not available at the last read."
        else -> "The last read failed; it retries every 6 hours."
    }
}

/** Settings > Capture schedule > Health Connect labels: the owner's watch steps and walk sessions become ground truth for calibrating walking/driving/sitting recognition. Off by default; stays on this phone. */
@Composable
fun HealthLabelsCard(onChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    val prefs = remember { HealthLabelPrefs.of(ctx) }
    val source = remember { HealthConnectSource(ctx) }
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var granted by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(prefs.enabled) }
    val availability = remember(tick) { runCatching { source.availability() }.getOrDefault(HealthAvailability.UNSUPPORTED) }
    LaunchedEffect(tick, availability) { granted = if (availability == HealthAvailability.AVAILABLE) runCatching { withContext(Dispatchers.IO) { source.permissionsGranted() } }.getOrDefault(false) else false }
    val launcher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { tick++; onChanged() }
    val stored = remember(tick) { runCatching { com.rokid.context.activity.HealthLabelStore(com.rokid.context.activity.HealthLabelStore.dir(ctx)).days() }.getOrDefault(emptyList()) }
    val ui = HealthLabelsUi(availability, granted, enabled, prefs.lastStatus, prefs.lastAtMs, prefs.lastDays, prefs.lastStepMinutes, prefs.lastSessions, stored.size, stored.firstOrNull()?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(java.sql.Date.valueOf(it.toString())) }, stored.lastOrNull()?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(java.sql.Date.valueOf(it.toString())) })
    HealthLabelsCardContent(ui, onToggle = { on -> enabled = on; prefs.enabled = on; HealthLabelScheduler.apply(ctx, on); if (on && granted) HealthLabelScheduler.runNow(ctx); tick++ },
        onAllow = { launcher.launch(HealthConnectSource.PERMISSIONS) },
        onReadNow = { scope.launch { val days = prefs.daysToRead(); val r = withContext(Dispatchers.IO) { HealthLabelSync(source, com.rokid.context.activity.HealthLabelStore(com.rokid.context.activity.HealthLabelStore.dir(ctx))).run(days) }; prefs.record(r, System.currentTimeMillis(), days); tick++ } })
}

@Composable
fun HealthLabelsCardContent(ui: HealthLabelsUi, onToggle: (Boolean) -> Unit, onAllow: () -> Unit, onReadNow: () -> Unit) {
    SettingsCard(Modifier.testTag("health_labels_card")) {
        Text("Health Connect labels", style = MaterialTheme.typography.titleMedium)
        SwitchRow("Use my watch steps and walks", "Reads steps per minute and walk sessions from Health Connect to check how well walking, driving and sitting are recognised. Stays on this phone; Delete all removes it.", ui.enabled, onToggle, tag = "health_labels_switch", enabled = ui.availability == HealthAvailability.AVAILABLE)
        NoticeText(ui.statusLine, tag = "health_labels_status")
        if (ui.availability == HealthAvailability.AVAILABLE && !ui.granted) SecondaryAction("Allow", onAllow, tag = "health_labels_allow")
        if (ui.availability == HealthAvailability.AVAILABLE && ui.granted && ui.enabled) SecondaryAction("Read now", onReadNow, tag = "health_labels_read")
    }
}
