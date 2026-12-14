package com.rokid.context.work.mydetails

import com.rokid.context.ai.detect.EnrolledPerson
import com.rokid.context.ai.detect.InMemoryFaceVault
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RelationLookupTest {
    private val vault = InMemoryFaceVault()
    private val lookup = VaultRelationLookup { vault }
    private fun person(id: String, name: String, relation: String?) = EnrolledPerson(id, name, listOf(floatArrayOf(1f)), null, relation)

    @Test fun matchingIgnoresCaseSpacesAndALeadingMy() = runBlocking {
        vault.save(person("a", "Asha", "Sister")); vault.save(person("r", "Ravi", " my Mom ")); vault.save(person("x", "Kiran", null))
        assertEquals(listOf("a"), lookup.personIdsForRelation("sister"))
        assertEquals(listOf("a"), lookup.personIdsForRelation("My sister"))
        assertEquals(listOf("r"), lookup.personIdsForRelation("MOM"))
        assertEquals(listOf("r"), lookup.personIdsForRelation("my mom"))
        assertEquals(emptyList<String>(), lookup.personIdsForRelation("wife")); assertEquals(emptyList<String>(), lookup.personIdsForRelation("  ")); assertEquals(emptyList<String>(), lookup.personIdsForRelation("my "))
    }

    @Test fun twoPeopleWithTheSameRelationBothMatch() = runBlocking {
        vault.save(person("a", "Asha", "cousin")); vault.save(person("r", "Ravi", "my cousin"))
        assertEquals(setOf("a", "r"), lookup.personIdsForRelation("cousin").toSet())
    }

    @Test fun relationOfAndRemovalAndNone() = runBlocking {
        vault.save(person("a", "Asha", "sister"))
        assertEquals("sister", lookup.relationOf("a")); assertNull(lookup.relationOf("nobody"))
        vault.remove("a"); assertNull(lookup.relationOf("a")); assertEquals(emptyList<String>(), lookup.personIdsForRelation("sister"))
        assertNull(RelationLookup.None.relationOf("a")); assertEquals(emptyList<String>(), RelationLookup.None.personIdsForRelation("sister"))
    }

    @Test fun cleanTrimsAndCapsAtFortyAndBlankIsNull() {
        assertEquals("sister", RelationLookup.clean("  sister ")); assertNull(RelationLookup.clean("   "))
        assertEquals(40, RelationLookup.clean("x".repeat(80))!!.length)
    }
}
