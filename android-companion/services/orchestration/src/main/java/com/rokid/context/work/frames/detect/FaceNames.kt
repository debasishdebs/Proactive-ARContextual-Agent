package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.DetectionTags
import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.FaceVault
import com.rokid.context.ai.detect.InMemoryFaceVault
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.orchestration.forget.ForgetActions
import com.rokid.context.orchestration.forget.OnDeviceModels

/**
 * "Recognise people by name" (v1.4.1): the one opt-in for faces. OFF by default and OFF when the prefs cannot be read; effective only while the master switch "Use on-device models" is also on. Its own prefs file, excluded from
 * backup and transfer (a restore never turns biometric matching on). Turning it OFF stops naming at once and keeps the enrolled people until the owner removes them.
 */
object FaceNames {
    const val PREFS = "face_names"
    private const val KEY = "enabled"

    /** The switch as the owner set it (the Settings screen shows this). */
    fun switchOn(context: Context): Boolean = runCatching { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, false) }.getOrDefault(false)
    fun setSwitch(context: Context, on: Boolean) { context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply() }

    /** Whether names may be matched right now: the switch and the master switch. */
    fun enabled(context: Context): Boolean = switchOn(context) && OnDeviceModels.enabled(context)

    /** Changes when someone is enrolled or removed (ids and template counts, no names): part of the detection scan signature, so earlier photos are scanned again for the new set. */
    fun signature(people: List<EnrolledPerson>): String = if (people.isEmpty()) "n0" else "n" + people.map { it.id + ":" + it.templates.size }.sorted().hashCode() + "b$BOX_VERSION"

    /** The `person:<slug>` token the tags of [name] carry. */
    fun token(name: String): String = DetectionTags.token("person", name)

    /**
     * Removing a person: their vault entry first (matching stops at once), then every note that names them, through the Forget service. The count tag ("2 people in the photo") names nobody and stays.
     * Returns false when the notes could not all be deleted (the vault entry is gone either way; a later sweep with [sweep] finishes it).
     */
    suspend fun removePerson(context: Context, vault: FaceVault, person: EnrolledPerson): Boolean { vault.remove(person.id); return sweep(context, token(person.name)) }

    /**
     * The newest [limit] photos on which [person] was identified, as the ids the common list opens ([PersonPhotoIds]): the PERSON notes carrying `person:<slug>`, one id per photo, newest first. A person removed
     * (their notes deleted) has none.
     */
    suspend fun photosOf(context: Context, person: EnrolledPerson, limit: Int = MAX_PHOTOS): List<String> {
        val token = token(person.name); val slug = token.removePrefix("person:")
        val dao = MemoryGraph.get(context).db.memoryDao()
        val seen = LinkedHashSet<String>(); var at = Long.MAX_VALUE; var id = "\uFFFF"
        while (seen.size < limit) {
            val page = dao.tagged(DetectionTags.PERSON, token, at, id, PAGE)
            if (page.isEmpty()) break
            page.forEach { m -> m.frameId?.let { seen += it } }
            at = page.last().createdAt; id = page.last().id
            if (page.size < PAGE) break
        }
        return seen.take(limit).map { PersonPhotoIds.encode(slug, it) }
    }

    /** Deletes every PERSON memory carrying [token] (live ones: forgotten rows are already gone). True when none is left. */
    suspend fun sweep(context: Context, token: String): Boolean {
        val dao = MemoryGraph.get(context).db.memoryDao()
        repeat(MAX_ROUNDS) {
            val ids = dao.tagged(DetectionTags.PERSON, token, Long.MAX_VALUE, "￿", PAGE).map { it.id }
            if (ids.isEmpty()) return true
            if (!ForgetActions.forgetFactsOutcome(context, ids).committed) return false
        }
        return dao.tagged(DetectionTags.PERSON, token, Long.MAX_VALUE, "￿", 1).isEmpty()
    }

    /** The version of what a name tag holds (1 = with the face box): a change restarts the scan so older tags are written again. */
    private const val BOX_VERSION = 1
    /** The newest photos a person's list holds (a route carries its ids). */
    const val MAX_PHOTOS = 300
    private const val PAGE = 200
    private const val MAX_ROUNDS = 50
}

/**
 * The process-wide [FaceVault]. The app installs the encrypted one with [installLazy] (the Keystore is first touched on first use, never on the main thread at start). If it cannot be made, people live in memory only (lost on a
 * restart) and a generic line is logged. [SecureFaceVault] keeps no cache, so there is no stale instance to wipe.
 */
object FaceVaults {
    @Volatile private var vault: FaceVault? = null
    @Volatile private var factory: (() -> FaceVault)? = null
    fun get(): FaceVault = vault ?: synchronized(this) {
        vault ?: (runCatching { factory?.invoke() }.onFailure { com.rokid.context.core.log.PcLog.w("FaceVaults", "encrypted store unavailable: people kept in memory only") }.getOrNull() ?: InMemoryFaceVault()).also { vault = it }
    }
    fun install(v: FaceVault) { vault = v }
    fun installLazy(make: () -> FaceVault) { synchronized(this) { factory = make; vault = null } }
    internal fun resetForTests() { synchronized(this) { vault = null; factory = null } }
}

/** The id of one row in a person's photo list: `<slug>~<frameId>` (the list knows whose box to draw); a plain frame id means no person. */
object PersonPhotoIds {
    private const val SEP = '~'
    fun encode(slug: String, frameId: String) = "$slug$SEP$frameId"
    /** (slug, frameId); the slug is empty for a plain frame id. */
    fun decode(id: String): Pair<String, String> = id.indexOf(SEP).let { i -> if (i <= 0) "" to id else id.substring(0, i) to id.substring(i + 1) }
}
