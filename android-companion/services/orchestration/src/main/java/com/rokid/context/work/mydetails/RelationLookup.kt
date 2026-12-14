package com.rokid.context.work.mydetails

/**
 * How the owner relates to an enrolled person ("sister", "wife"), asked by Ask's evidence cards. Both calls answer from stored data only; a relation word
 * is matched exactly as the store keeps it (the caller passes it lowercase). [None] knows nobody: no card shows a relation and no relation word in a question names anyone.
 */
interface RelationLookup {
    /** The relation of the person with [personId] to the owner, or null when none is stored. */
    suspend fun relationOf(personId: String): String?

    /** The ids of the people whose relation is [relation] (empty when none or unknown). */
    suspend fun personIdsForRelation(relation: String): List<String>

    object None : RelationLookup {
        override suspend fun relationOf(personId: String): String? = null
        override suspend fun personIdsForRelation(relation: String): List<String> = emptyList()
    }
}
