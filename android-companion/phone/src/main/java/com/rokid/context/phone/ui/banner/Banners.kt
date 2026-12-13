package com.rokid.context.phone.ui.banner

import com.rokid.context.core.model.CaptureState
import com.rokid.context.core.model.LinkState
import com.rokid.context.core.model.PauseRecord
import com.rokid.context.core.ui.components.BannerTone

enum class IndexState {
    NONE, NEEDED, RUNNING,
    /** Auto-rebuild stopped after repeated canary drift (Task 11); only the user's Rebuild resumes it. */
    UNSTABLE,
    /** Gaps G6: on-device index work waits for a charger (at or below the battery level set in Settings > Capture, not charging). */
    BATTERY_PAUSED,
    /** 2026-11-08: no Embeddings model is bound, so Ask and search use keyword matches only (it used to degrade silently). */
    EMBED_NOT_SET;

    companion object {
        fun of(h: com.rokid.context.memory.IndexHealth): IndexState = when (h) {
            com.rokid.context.memory.IndexHealth.NONE -> NONE
            com.rokid.context.memory.IndexHealth.NEEDED -> NEEDED
            com.rokid.context.memory.IndexHealth.RUNNING -> RUNNING
        }

        /**
         * [unstable] = `PrefsIndexClock.observeUnstable()`; it wins, because no build runs while it holds. Without an EMBED
         * model ([embedBound] false) there is nothing to rebuild, so it is not shown (the next index run clears the streak).
         */
        fun of(h: com.rokid.context.memory.IndexHealth, unstable: Boolean, embedBound: Boolean): IndexState =
            if (unstable && embedBound) UNSTABLE else of(h)

        /**
         * [batteryPaused] = `PrefsIndexClock.observeBatteryPaused()` (Gaps G6): after unstable, before needed/running. [semanticWanted] = the
         * retrieval mode is not Lexical: only then is a missing Embeddings model worth a banner ([EMBED_NOT_SET]).
         */
        fun of(h: com.rokid.context.memory.IndexHealth, unstable: Boolean, embedBound: Boolean, batteryPaused: Boolean, semanticWanted: Boolean = true): IndexState = when {
            unstable && embedBound -> UNSTABLE
            batteryPaused && embedBound -> BATTERY_PAUSED
            !embedBound && semanticWanted -> EMBED_NOT_SET
            else -> of(h)
        }
    }
}
enum class BannerKind { AI_BLOCKED, CLOUD_MODEL, BATTERY_SAVER, GLASSES_DISCONNECTED, PROTOCOL_MISMATCH, CAPTURE_DEFERRED, CAPTURE_PAUSED, INDEX, STORAGE, RETENTION_NOTICE }
enum class BannerAction { FIX_AI, RECONNECT, RESUME, REBUILD_INDEX, DISMISS_NOTICE }

/** Everything the banner needs; [aiBlockedText] is the hub's short `Health.Blocked` text, never an exception message. */
data class BannerInputs(
    val aiBlockedText: String? = null,
    /** The cloud model is not answering ([com.rokid.context.ai.CloudHealth]): the title built by [BannerResolver.cloudTitle], null when it is fine. */
    val cloudText: String? = null,
    val link: LinkState = LinkState.CONNECTED,
    val capture: CaptureState? = null,
    val pipelineEnabled: Boolean = true,
    val index: IndexState = IndexState.NONE,
    val storagePct: Int? = null,
    /** Phase 7: the active pause records, and when the last Resume finished (both phone clock). */
    val pauses: List<PauseRecord> = emptyList(),
    val lastResumeAtMs: Long? = null,
    val nowMs: Long = 0,
    /** G7: Android Battery Saver is on, so asks are paused. */
    val batterySaver: Boolean = false,
    /** The phone watchdog's line ("Glasses not connected · last heard 7 min ago"); replaces the title of the glasses banner. */
    val glassesNote: String? = null,
    /** Retention v3 (K5): the one-time notice that clean-up no longer deletes text; false once the user dismissed it. */
    val retentionNotice: Boolean = false,
)

data class BannerSpec(
    val kind: BannerKind,
    val tone: BannerTone,
    val title: String,
    val actionLabel: String? = null,
    val action: BannerAction? = null,
)

/**
 * spec §2.2, revised by the 2026-11-13 ruling: [candidates] lists every active banner, highest severity first. Home shows them all as
 * swipeable tiles with page dots ([BannerPager]; the first page is the most severe, one banner = no dots). [resolve] is the single most
 * severe banner, for callers that show only one (the Activity screen, StatusUi.banner).
 */
object BannerResolver {
    private const val MAX_TEXT = 60
    const val EMBED_NOT_SET_TITLE = "Semantic search is off \u00b7 no Embeddings model"
    /** Retention v3 (K5): shown once. Auto-delete is not in this version, so the notice does not mention it. */
    const val RETENTION_NOTICE_TITLE = "Clean-up no longer deletes the details of your photos. Forget removes them."
    /** "Still paused on glasses - Resume?" shows for 10 minutes after a Resume. */
    const val STILL_PAUSED_MS = 10 * 60_000L

    fun resolve(i: BannerInputs): BannerSpec? = candidates(i).firstOrNull()

    /** "Cloud model not responding · rate limit (429) · for 23 min": a fixed vocabulary and a duration, never provider text. */
    fun cloudTitle(s: com.rokid.context.ai.CloudHealth.Snapshot, nowMs: Long): String {
        val what = when (s.kind) {
            com.rokid.context.ai.CloudHealth.Kind.RATE_LIMIT -> "rate limit (429)"
            com.rokid.context.ai.CloudHealth.Kind.SERVER -> "server error"
            com.rokid.context.ai.CloudHealth.Kind.AUTH -> "key rejected"
            com.rokid.context.ai.CloudHealth.Kind.TIMEOUT -> "requests timing out"
        }
        val minutes = ((nowMs - s.sinceMs) / 60_000L).coerceAtLeast(0)
        return if (minutes < 1) "Cloud model not responding \u00b7 $what" else "Cloud model not responding \u00b7 $what \u00b7 for $minutes min"
    }

    fun candidates(i: BannerInputs): List<BannerSpec> = listOfNotNull(
        i.aiBlockedText?.let { BannerSpec(BannerKind.AI_BLOCKED, BannerTone.CORAL, "AI unavailable · ${short(it)}", "Fix now", BannerAction.FIX_AI) },
        i.cloudText?.let { BannerSpec(BannerKind.CLOUD_MODEL, BannerTone.AMBER, it, "Check model", BannerAction.FIX_AI) },
        if (i.batterySaver) BannerSpec(BannerKind.BATTERY_SAVER, BannerTone.AMBER, com.rokid.context.orchestration.AskActions.BATTERY_SAVER) else null,
        if (i.glassesNote != null && i.link != LinkState.NOT_AUTHORIZED) BannerSpec(BannerKind.GLASSES_DISCONNECTED, BannerTone.SKY, i.glassesNote, "Open on glasses", BannerAction.RECONNECT)
        else when (i.link) {
            LinkState.OFFLINE -> BannerSpec(BannerKind.GLASSES_DISCONNECTED, BannerTone.SKY, "Glasses disconnected", "Reconnect", BannerAction.RECONNECT)
            LinkState.CLOSED_ON_GLASSES -> BannerSpec(BannerKind.GLASSES_DISCONNECTED, BannerTone.SKY, "Closed on glasses \u00b7 capture stopped", "Open on glasses", BannerAction.RECONNECT)
            LinkState.NOT_AUTHORIZED -> BannerSpec(BannerKind.GLASSES_DISCONNECTED, BannerTone.SKY, "Glasses not authorized", "Reconnect", BannerAction.RECONNECT)
            else -> null
        },
        if (i.link == LinkState.VERSION_MISMATCH) BannerSpec(BannerKind.PROTOCOL_MISMATCH, BannerTone.CORAL, "Update Proactive Context on your glasses") else null,
        when (val c = i.capture) {
            is CaptureState.Deferred -> BannerSpec(BannerKind.CAPTURE_DEFERRED, BannerTone.AMBER, "Capture deferred · ${short(c.reason)}")
            is CaptureState.Blocked -> BannerSpec(BannerKind.CAPTURE_DEFERRED, BannerTone.AMBER, "Capture blocked · ${short(c.reason)}")
            else -> null
        },
        if (!i.pipelineEnabled || i.capture is CaptureState.Paused || i.pauses.isNotEmpty()) {
            // Phase 7: Resume resumes the ids shown now. Still paused soon after a Resume = the glasses hold a pause the
            // phone didn't know when it resumed (R-11); the second Resume names the now-visible ids.
            val recent = i.lastResumeAtMs?.let { i.nowMs - it in 0..STILL_PAUSED_MS } == true
            val title = if (recent) "Still paused on glasses \u2014 Resume?" else "Capture paused"
            BannerSpec(BannerKind.CAPTURE_PAUSED, BannerTone.SLATE, title, "Resume", BannerAction.RESUME)
        } else null,
        when (i.index) {
            IndexState.NEEDED -> BannerSpec(BannerKind.INDEX, BannerTone.SKY, "Memory index needs a rebuild")
            IndexState.RUNNING -> BannerSpec(BannerKind.INDEX, BannerTone.SKY, "Rebuilding memory index…")
            IndexState.UNSTABLE -> BannerSpec(BannerKind.INDEX, BannerTone.AMBER, "Memory index unstable", "Rebuild", BannerAction.REBUILD_INDEX)
            IndexState.BATTERY_PAUSED -> BannerSpec(BannerKind.INDEX, BannerTone.SKY, "On-device search paused to save battery")
            IndexState.EMBED_NOT_SET -> BannerSpec(BannerKind.INDEX, BannerTone.SKY, EMBED_NOT_SET_TITLE, "Set up", BannerAction.FIX_AI)
            IndexState.NONE -> null
        },
        i.storagePct?.let { p ->
            when {
                p >= 90 -> BannerSpec(BannerKind.STORAGE, BannerTone.CORAL, "Memory storage $p% full \u00b7 raise the limit in Settings \u2192 Memory")
                p >= 70 -> BannerSpec(BannerKind.STORAGE, BannerTone.AMBER, "Memory storage $p% full \u00b7 raise the limit in Settings \u2192 Memory")
                else -> null
            }
        },
        if (i.retentionNotice) BannerSpec(BannerKind.RETENTION_NOTICE, BannerTone.SKY, RETENTION_NOTICE_TITLE, "Got it", BannerAction.DISMISS_NOTICE) else null,
    )

    private fun short(text: String): String {
        val t = text.replace('\n', ' ').trim()
        return if (t.length <= MAX_TEXT) t else t.take(MAX_TEXT - 1).trimEnd() + "…"
    }
}
