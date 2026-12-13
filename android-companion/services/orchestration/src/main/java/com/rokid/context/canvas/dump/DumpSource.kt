package com.rokid.context.canvas.dump

import kotlinx.serialization.json.JsonObject

/** One item of a dump page: its paging [cursor] (the value a client sends back as `after`) and its JSON. */
class DumpItem(val cursor: String, val json: JsonObject)

/**
 * The read side of the Developer dump API (design 2026-11-26): everything the route may answer, as JSON items, READ-ONLY. The production implementation is [DumpReader]; the route tests use a fake.
 * Items a Forget removed (tombstoned Moments and photos) never come back. Every reader call may throw; the route answers a fixed 500.
 */
interface DumpSource {
    suspend fun manifest(): JsonObject
    /** With [ascending] false every page reads newest first and [after] is the last item of the previous page (the page holds the items BEFORE it). */
    /** Moments whose second lies in [fromMs, toMs], after the Moment id [after] (exclusive), at most [limit]. */
    suspend fun moments(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean = true): List<DumpItem>
    /** Scenes starting in [fromMs, toMs], after the cursor [after] (`<startMs>:<sceneId>`). */
    suspend fun scenes(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean = true): List<DumpItem>
    /** Marks (not their intent rows) in [fromMs, toMs], after the cursor [after] (`<atMs>:<labelId>`). */
    suspend fun marks(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean = true): List<DumpItem>
    /** B3 (opt-in object type `place_attempt`): the place card history rows with their layer record and label, in [fromMs, toMs] on their time, after the cursor [after] (`<atMs>:<rowId>`). Place ids, numbers and tokens only. */
    suspend fun placeAttempts(fromMs: Long, toMs: Long, after: String?, limit: Int, ascending: Boolean = true): List<DumpItem> = emptyList()
    /** The user's pins (a small list: no paging). */
    suspend fun pins(): List<JsonObject>
    /** Activity training timeline (design 2026-12-08): the day files' counts. Default: an empty answer (tests, no timeline). */
    suspend fun activityManifest(): JsonObject = JsonObject(emptyMap())
    /** One page of a day file from byte offset [ActivityQuery.after]; null = no such day. Joined when [ActivityQuery.join]. */
    suspend fun activityPage(q: ActivityQuery): ActivityPage? = null
    /** The stored JPEG (or PNG, WebP) bytes of a live photo and its content type, null when the photo is gone, forgotten, unreadable or over [MAX_PHOTO_BYTES]. */
    suspend fun photo(frameId: String): DumpPhoto?

    companion object {
        const val MAX_PHOTO_BYTES = 12 * 1024 * 1024
        const val MAX_PAGE_ITEMS = 200
        const val MAX_PAGE_BYTES = 2 * 1024 * 1024
    }
}

class DumpPhoto(val bytes: ByteArray, val contentType: String)

/** What a client asked of one day of the activity export. [kinds] are record kinds (meta, ctx, frame, hint, sess); the flags are the `include=` words (text default on, vectors and loc default off, join default on). */
class ActivityQuery(
    val day: String, val after: Long, val limit: Int, val kinds: Set<String>,
    val text: Boolean = true, val vecImage: Boolean = false, val vecText: Boolean = false, val loc: Boolean = false, val join: Boolean = true,
    /** The byte budget of the page BODY (items and their newlines): the reader enforces it while it assembles, the route leaves room for the trailer. */
    val maxBytes: Int = DEFAULT_PAGE_BYTES,
) { companion object { const val DEFAULT_PAGE_BYTES = DumpSource.MAX_PAGE_BYTES - 4096 } }

/** One exported line: its JSON (stored fields + `id`, `hour`, `dow`, and `join` for a frame) and the byte offset after it. */
class ActivityItem(val json: JsonObject, val endOffset: Long)

/** [next] = where to continue; [eof] = the end of the complete lines was reached; [bad] lines skipped (only those BEFORE [next]); [gone] frames dropped because Forget removed them (or they never reached the database). */
/** Delete all left a cleanup pending (its durable marker is set, e.g. the timeline folder could not be deleted): the activity routes refuse until it completes (review2 P1-d). */
class ActivityCleanupPending : Exception("cleanup pending")

class ActivityPage(val items: List<ActivityItem>, val next: Long, val eof: Boolean, val bad: Int, val gone: Int, /** single rows over the whole budget that were skipped (counted through [next] like bad and gone) */ val oversize: Int = 0)
