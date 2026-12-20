package com.rokid.context.ai.detect

/**
 * One person the owner enrolled (v1.4.1): [templates] are L2-normalised SFace embeddings, one per reference photo, [thumbnail] a small JPEG so the owner can see who is who. Biometric data: never logged
 * (the [toString] says neither the name nor any number), never a memory. [relation] is what the owner typed on the contact card ("sister"); personal data like the name, null when not set.
 * [negatives] (v1.26, "Not them") are embeddings of faces the owner said are NOT this person, newest last, at most [FaceEnrolment.MAX_NEGATIVES]: biometric like the templates, never logged.
 */
class EnrolledPerson(val id: String, val name: String, val templates: List<FloatArray>, val thumbnail: ByteArray?, val relation: String? = null, val negatives: List<FloatArray> = emptyList()) {
    fun withRelation(relation: String?) = EnrolledPerson(id, name, templates, thumbnail, relation, negatives)
    fun withTemplates(templates: List<FloatArray>) = EnrolledPerson(id, name, templates, thumbnail, relation, negatives)
    fun withNegatives(negatives: List<FloatArray>) = EnrolledPerson(id, name, templates, thumbnail, relation, negatives)
    override fun toString() = "EnrolledPerson(templates=${templates.size}, negatives=${negatives.size})"
}

/**
 * Where enrolled people live. The encrypted implementation is wired by the app; nothing here decides how they are stored. [wipe] removes every person (Delete all).
 */
interface FaceVault {
    suspend fun people(): List<EnrolledPerson>
    suspend fun save(person: EnrolledPerson)
    suspend fun remove(personId: String)
    suspend fun wipe()

    /** Changes only the person's relation (null or blank clears it); false when the person is not there or it could not be stored. The default re-saves the person; the encrypted vault rewrites its small meta entry alone, so a person never disappears for a moment. */
    suspend fun setRelation(personId: String, relation: String?): Boolean {
        val p = people().firstOrNull { it.id == personId } ?: return false
        return runCatching { save(p.withRelation(relation)) }.isSuccess
    }

    /** Replaces only the person's templates (v1.21, more reference photos); false when the person is not there or it could not be stored. The default re-saves the person; the encrypted vault rewrites its templates entry alone in one atomic write, so the person never disappears and a failed write keeps the old templates. */
    suspend fun setTemplates(personId: String, templates: List<FloatArray>): Boolean {
        val p = people().firstOrNull { it.id == personId } ?: return false
        return runCatching { save(p.withTemplates(templates)) }.isSuccess
    }

    /**
     * Adds one reference face (v1.26, "Who is this?") to the person's templates, in one step: it also drops the person's "Not them" faces that are this same face (else the face would stay vetoed). False when the person is not there, the set is
     * full ([FaceEnrolment.MAX_TEMPLATES]), [guard] says no (asked inside the vault's lock right before the write: Delete all or naming off since the caller read the photo) or it could not be stored; true without a change when nothing needs changing. The encrypted vault reads and writes under its lock.
     */
    suspend fun addTemplate(personId: String, embedding: FloatArray, guard: suspend () -> Boolean = { true }): Boolean {
        val p = people().firstOrNull { it.id == personId } ?: return false
        val kept = p.negatives.filter { !FaceMatcher.sameFace(it, embedding) }; val has = p.templates.any { it.contentEquals(embedding) }
        if (has && kept.size == p.negatives.size) return true
        if (!has && p.templates.size >= FaceEnrolment.MAX_TEMPLATES) return false
        if (!guard()) return false
        return try { save(p.withTemplates(if (has) p.templates else p.templates + embedding).withNegatives(kept)); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
    }

    /** Saves a person made from a face ("Who is this?"): false when [guard] says no (asked inside the vault's lock right before the write) or it could not be stored; a failed save leaves no half person. */
    suspend fun create(person: EnrolledPerson, guard: suspend () -> Boolean = { true }): Boolean {
        if (!guard()) return false
        return try { save(person); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
    }

    /** Ids whose unreadable-for-good "Not them" entry was found corrupt and reset since the last call (a one-time note the UI may show); the default has none. */
    suspend fun takeCorrectionsReset(): Set<String> = emptySet()

    /** Adds one "not this person" face (v1.26) to the person's negatives, newest wins when [FaceEnrolment.MAX_NEGATIVES] are kept; false when the person is not there, [guard] says no or it could not be stored. The encrypted vault does the read and the write in one step under its lock. */
    suspend fun addNegative(personId: String, embedding: FloatArray, guard: suspend () -> Boolean = { true }): Boolean {
        val p = people().firstOrNull { it.id == personId } ?: return false
        if (!guard()) return false
        return try { save(p.withNegatives((p.negatives.filter { !it.contentEquals(embedding) } + embedding).takeLast(FaceEnrolment.MAX_NEGATIVES))); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
    }

    /** Replaces the person's negatives (empty clears them: "Reset corrections"); false when the person is not there or it could not be stored. */
    suspend fun setNegatives(personId: String, negatives: List<FloatArray>): Boolean {
        val p = people().firstOrNull { it.id == personId } ?: return false
        return try { save(p.withNegatives(negatives)); true } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
    }
}

/** A vault that keeps people in memory only: the tests' vault and the app's stand-in until the encrypted store is wired. */
class InMemoryFaceVault : FaceVault {
    private val items = LinkedHashMap<String, EnrolledPerson>()
    override suspend fun people(): List<EnrolledPerson> = synchronized(items) { items.values.toList() }
    override suspend fun save(person: EnrolledPerson) { synchronized(items) { items[person.id] = person } }
    override suspend fun remove(personId: String) { synchronized(items) { items.remove(personId) } }
    override suspend fun wipe() { synchronized(items) { items.clear() } }
}
