package com.rokid.context.phone.hub

/**
 * WP-E: the "restore place cards" prompt of ONE hub run. After [threshold] CONSECUTIVE place attempts that had no usable fix because the `location` foreground type is not held (and the
 * permission is granted and system Location is ON: the typed refusal only says no-fg-type then), it asks once (a notification when those are enabled, and always an in-app row). Any attempt
 * with a usable fix or another refusal ends the streak; the type becoming held clears the prompt. Once per run: a new service run builds a new instance (the count never survives a restart).
 * Counts only; no position, no id. No background-location permission is involved: the tap opens the app and the existing resume path re-adds the type.
 */
class PlaceRestorePrompt(
    private val threshold: Int = THRESHOLD,
    /** The location type is held now (a restore that already happened: no prompt is raised). */
    initiallyHeld: Boolean = false,
    /** Called with true when the prompt starts to be needed, false when it is cleared. Runs UNDER the prompt's lock, so a raise and a clear are delivered in the order they were decided. Must be cheap. */
    private val onNeeded: (Boolean) -> Unit,
) {
    private var streak = 0
    private var shown = false
    private var needed = false
    private var held = initiallyHeld

    @Synchronized fun streak(): Int = streak
    @Synchronized fun needed(): Boolean = needed

    /** One place attempt that asked for a fix: [noFgType] = no usable fix and the one-shot request was refused for the missing location type. A report that arrives after the type is held is stale and ignored. */
    @Synchronized fun onAttempt(noFgType: Boolean) {
        if (!noFgType) { streak = 0; return }
        if (held) return
        streak += 1
        if (streak >= threshold && !shown) { shown = true; needed = true; onNeeded(true) }
    }

    /** The service's `locationHeld` changed. Held = restored: the streak and the prompt end, and a delayed report can no longer raise it. */
    @Synchronized fun onLocationHeld(isHeld: Boolean) {
        held = isHeld
        if (!isHeld) return
        streak = 0
        if (needed) { needed = false; onNeeded(false) }
    }

    companion object {
        const val THRESHOLD = 3
    }
}
