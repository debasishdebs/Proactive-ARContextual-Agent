package com.rokid.context.ai.detect

/**
 * One person the owner enrolled (v1.4.1): [templates] are L2-normalised SFace embeddings, one per reference photo, [thumbnail] a small JPEG so the owner can see who is who. Biometric data: never logged
 * (the [toString] says neither the name nor any number), never a memory. [relation] is what the owner typed on the contact card ("sister"); personal data like the name, null when not set.
 */
class EnrolledPerson(val id: String, val name: String, val templates: List<FloatArray>, val thumbnail: ByteArray?, val relation: String? = null) {
    fun withRelation(relation: String?) = EnrolledPerson(id, name, templates, thumbnail, relation)
    fun withTemplates(templates: List<FloatArray>) = EnrolledPerson(id, name, templates, thumbnail, relation)
    override fun toString() = "EnrolledPerson(templates=${templates.size})"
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
}

/** A vault that keeps people in memory only: the tests' vault and the app's stand-in until the encrypted store is wired. */
class InMemoryFaceVault : FaceVault {
    private val items = LinkedHashMap<String, EnrolledPerson>()
    override suspend fun people(): List<EnrolledPerson> = synchronized(items) { items.values.toList() }
    override suspend fun save(person: EnrolledPerson) { synchronized(items) { items[person.id] = person } }
    override suspend fun remove(personId: String) { synchronized(items) { items.remove(personId) } }
    override suspend fun wipe() { synchronized(items) { items.clear() } }
}
