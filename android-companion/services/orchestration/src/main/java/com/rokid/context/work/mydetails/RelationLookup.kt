package com.rokid.context.work.mydetails

import com.rokid.context.ai.detect.FaceVault

/**
 * How a relation the owner typed on a contact card ("sister", "mom") maps to people (v1.16). Relations are personal data: nothing here logs one, and they live only in the encrypted face vault.
 * Matching ignores case, surrounding spaces and a leading "my ", so "wife" and "My wife" are the same relation.
 */
interface RelationLookup {
    /** The relation set for [personId], or null (no such person, or none set). */
    suspend fun relationOf(personId: String): String?
    /** Ids of everyone whose relation matches [relation]; empty for a blank or unknown one. */
    suspend fun personIdsForRelation(relation: String): List<String>

    /** Knows nobody: the default until a vault is wired. */
    object None : RelationLookup {
        override suspend fun relationOf(personId: String): String? = null
        override suspend fun personIdsForRelation(relation: String): List<String> = emptyList()
    }

    companion object {
        const val MAX_CHARS = 40

        /** What is stored: trimmed, at most [MAX_CHARS], null when blank. */
        fun clean(raw: String): String? = raw.trim().take(MAX_CHARS).trim().takeIf { it.isNotEmpty() }

        /** The form two relations are compared in: lower case, trimmed, no leading "my ". */
        fun normalize(raw: String): String = raw.trim().lowercase().removePrefix("my ").trim()
    }
}

/** [RelationLookup] over the [FaceVault] (read at call time, so a new or removed person shows at once). */
class VaultRelationLookup(private val vault: () -> FaceVault) : RelationLookup {
    override suspend fun relationOf(personId: String): String? = vault().people().firstOrNull { it.id == personId }?.relation

    override suspend fun personIdsForRelation(relation: String): List<String> {
        val wanted = RelationLookup.normalize(relation).takeIf { it.isNotEmpty() } ?: return emptyList()
        return vault().people().filter { p -> p.relation?.let { RelationLookup.normalize(it) } == wanted }.map { it.id }
    }
}
