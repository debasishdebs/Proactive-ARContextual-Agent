package com.rokid.context.glasses.overlay

import com.rokid.context.core.model.Command
import com.rokid.context.core.model.DismissWhy
import com.rokid.context.core.model.PlaceCardInfo

/**
 * D23 P2-5 + R2-5: why a place card left the glasses, and how long it had been up (a monotonic clock, never the wall clock). The phone hides a place for 3 h only for a wearer's quick dismissal gesture ([DismissWhy.USER] under
 * [DismissWhy.QUICK_MS]); the timeout, an answer taking over, a level change, a pause zone, head motion and a phone withdrawal are [DismissWhy.TIMEOUT] or [DismissWhy.WITHDRAWN] and only clear the instance.
 *
 * The gesture is reported ONCE, AT GESTURE TIME ([userDismissed] returns the command to send now, timed on [mono]); the later UI update that removes the card ([left]) then sends nothing, so a slow update or a direct card A -> B
 * transition can neither re-time the dismissal nor lose it. A timeout is [DismissWhy.TIMEOUT] when the card ran its ACTUAL allowed time (the limit cut by its deadline, fixed at the first draw) or the caller saw the timeout. Pure state.
 */
class PlaceDismissTracker(private val mono: () -> Long) {
    private var key: String? = null
    private var shownAt = 0L
    private var allowedMs = 0L
    private var sentKey: String? = null

    private fun keyOf(c: PlaceCardInfo) = c.id ?: c.title

    /** The card is on screen (called at every draw; only the first draw of an instance starts the clock and fixes [allowedMs]: how long this draw may show it, after its deadline cut). */
    @Synchronized fun shown(card: PlaceCardInfo, allowedMs: Long = card.limitMs()) {
        val k = keyOf(card)
        if (k != key) { key = k; shownAt = mono(); this.allowedMs = allowedMs; sentKey = null }
    }

    /** The wearer dismissed [card] with a gesture (never called for timeout, takeover, level change, zone or motion): the command to send NOW, once; null when it was already sent. */
    @Synchronized fun userDismissed(card: PlaceCardInfo): Command.DismissPlace? {
        val k = keyOf(card)
        if (sentKey == k) return null
        val shownMs = if (k == key) (mono() - shownAt).coerceAtLeast(0L) else null
        sentKey = k
        return Command.DismissPlace(card.title, card.id, if (shownMs != null) DismissWhy.USER else DismissWhy.WITHDRAWN, shownMs)
    }

    /** [card] left the screen: the command that tells the phone, with the reason and how long it was shown; null when the wearer's gesture already told it. [timedOut] = the caller saw the card's time run out. */
    @Synchronized fun left(card: PlaceCardInfo, timedOut: Boolean = false): Command.DismissPlace? {
        val k = keyOf(card)
        val already = sentKey == k
        val shownMs = if (k == key) (mono() - shownAt).coerceAtLeast(0L) else null
        if (k == key) { key = null; sentKey = null } else if (already) sentKey = null
        if (already) return null
        val why = if (shownMs != null && (timedOut || shownMs >= allowedMs - TIMEOUT_SLACK_MS)) DismissWhy.TIMEOUT else DismissWhy.WITHDRAWN
        return Command.DismissPlace(card.title, card.id, why, shownMs)
    }

    companion object { const val TIMEOUT_SLACK_MS = 500L }
}
