package com.rokid.context.phone.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.rokid.context.core.ui.components.SegmentedSwitch
import com.rokid.context.core.ui.components.SoftCard
import com.rokid.context.core.ui.theme.PcColors
import com.rokid.context.phone.mark.PhoneMarkState
import com.rokid.context.phone.mark.PhoneMarkText
import com.rokid.context.phone.mark.PhoneMarkTimer

/** What the "Mark a moment" card does, as callbacks (the ViewModel in production). */
class MarkMomentActions(val choose: (Int) -> Unit, val mark: () -> Unit, val cancel: () -> Unit, val markAnyway: () -> Unit, val dismiss: () -> Unit) {
    companion object { val None = MarkMomentActions({}, {}, {}, {}, {}) }
}

/** Small and plain, next to the Ask card: pick Now / 3 s / 5 s, press Mark; then a big countdown with Cancel, so the wearer can look up before the glasses take the photo. */
@Composable
fun MarkMomentCard(state: PhoneMarkState, delaySeconds: Int, actions: MarkMomentActions) {
    val haptic = LocalHapticFeedback.current
    // a short tick each second, a stronger one at zero (the card leaves the counting state)
    LaunchedEffect((state as? PhoneMarkState.Counting)?.remaining) { if (state is PhoneMarkState.Counting) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
    LaunchedEffect(state is PhoneMarkState.Saving || state is PhoneMarkState.LinkDown) { if (state is PhoneMarkState.Saving || state is PhoneMarkState.LinkDown) haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
    SoftCard(Modifier.padding(horizontal = 16.dp).fillMaxWidth().testTag("mark_moment")) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Mark a moment", style = MaterialTheme.typography.titleMedium, color = PcColors.Ink)
            when (state) {
                PhoneMarkState.Idle -> {
                    val labels = listOf("Now", "In 3 s", "In 5 s")
                    SegmentedSwitch(labels, PhoneMarkTimer.DELAYS.indexOf(delaySeconds).coerceAtLeast(0), { actions.choose(PhoneMarkTimer.DELAYS[it]) }, Modifier.testTag("mark_delay"))
                    Button(onClick = actions.mark, modifier = Modifier.testTag("mark_go")) { Text("Mark") }
                }
                is PhoneMarkState.Counting -> {
                    Text("${state.remaining}", style = MaterialTheme.typography.displayLarge, color = PcColors.Ink, modifier = Modifier.testTag("mark_count"))
                    Text("Look at the moment. The glasses capture at zero.", style = MaterialTheme.typography.bodyMedium, color = PcColors.InkSoft)
                    OutlinedButton(onClick = actions.cancel, modifier = Modifier.testTag("mark_cancel")) { Text("Cancel") }
                }
                is PhoneMarkState.LinkDown -> {
                    Text(PhoneMarkText.LINK_DOWN, style = MaterialTheme.typography.bodyMedium, color = PcColors.Ink, modifier = Modifier.testTag("mark_link_down"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = actions.markAnyway, modifier = Modifier.testTag("mark_anyway")) { Text("Mark without photo") }
                        OutlinedButton(onClick = actions.cancel, modifier = Modifier.testTag("mark_cancel")) { Text("Cancel") }
                    }
                }
                is PhoneMarkState.Saving -> Text("Marking…", style = MaterialTheme.typography.bodyMedium, color = PcColors.InkSoft)
                is PhoneMarkState.Done -> {
                    Text(PhoneMarkText.done(state.result), style = MaterialTheme.typography.bodyMedium, color = PcColors.Ink, modifier = Modifier.testTag("mark_result"))
                    TextButton(onClick = actions.dismiss, modifier = Modifier.testTag("mark_ok")) { Text("OK") }
                }
            }
        }
    }
}
