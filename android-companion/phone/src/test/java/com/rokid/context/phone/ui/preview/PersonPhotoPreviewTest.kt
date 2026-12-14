package com.rokid.context.phone.ui.preview

import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.ai.detect.NormBox
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.shell.Routes
import com.rokid.context.work.frames.detect.PersonPhotoIds
import com.rokid.context.work.frames.detect.PersonPhotoRef
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.phone.ui.list.ListKind
import com.rokid.context.phone.ui.list.RecordListSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class PersonPhotoPreviewTest {
    private val frames = listOf(FrameEntity("f1", 1_000, "/p/f1.jpg", "rokid_glasses", "frame"), FrameEntity("f2", 2_000, "/p/f2.jpg", "rokid_glasses", "frame"))
    private fun data(byPerson: Map<String, List<PersonPhotoRef>>): ActivityData = object : ActivityData by FakeActivityData(frames = frames) {
        override suspend fun personPhotos(personId: String) = byPerson[personId].orEmpty()
    }
    private fun ref(f: String, b: BoxFraction?) = PersonPhotoRef(f, b?.let { NormBox(it.x, it.y, it.w, it.h) })
    private val today = LocalDate.of(2026, 12, 14)
    private fun source(d: ActivityData, ids: List<String>, opened: MutableList<String> = mutableListOf()) = RecordListSource(ListKind.PERSON_PHOTOS, ids, d, { Fixtures.ZONE }, { today }, onPreview = { opened += it })

    private val who = PersonPhotoIds.of("c0ffee00-1111-4222-8333-444455556666")

    @Test fun eachRowShowsThePhotoWithThatPersonsBoxNewestFirst() = runBlocking {
        val b1 = BoxFraction(0.1f, 0.2f, 0.3f, 0.4f); val b2 = BoxFraction(0.5f, 0.5f, 0.2f, 0.2f)
        val items = source(data(mapOf("c0ffee00-1111-4222-8333-444455556666" to listOf(ref("f1", b1), ref("f2", b2)))), listOf(who)).load()
        assertEquals(listOf("f2", "f1"), items.map { it.id })
        assertEquals("/p/f2.jpg", items[0].photo!!.path); assertEquals(b2, items[0].photo!!.box); assertEquals(b1, items[1].photo!!.box)
    }

    @Test fun aPersonWithNoPhotosOrAnUnknownIdShowsNothing() = runBlocking {
        assertEquals(emptyList<Any>(), source(data(emptyMap()), listOf(who)).load())
    }

    @Test fun anOlderNoteWithoutABoxStillShowsThePhoto() = runBlocking {
        val items = source(data(mapOf("c0ffee00-1111-4222-8333-444455556666" to listOf(ref("f1", null)))), listOf(who)).load()
        assertNotNull(items.single().photo); assertNull(items.single().photo!!.box)
    }

    @Test fun aTapOpensThePhotoLikeAnyFrame() = runBlocking {
        val opened = mutableListOf<String>(); val src = source(data(mapOf("c0ffee00-1111-4222-8333-444455556666" to listOf(ref("f1", null)))), listOf(who), opened)
        src.actionFor(src.load().single())!!.run { }
        assertEquals(listOf("frame:f1"), opened)
    }

    @Test fun aPlainFrameIdStillLoadsWithoutABox() = runBlocking {
        assertNull(source(data(emptyMap()), listOf("f1")).load().single().photo!!.box)
    }

    @Test fun anEmptyListSaysSo() = runBlocking {
        val src = source(data(emptyMap()), emptyList()); assertEquals(emptyList<Any>(), src.load()); assertEquals(ListKind.PERSON_PHOTOS.empty, src.emptyText)
    }

    @Test fun theRouteAndTheIdsCarryOnlyTheOpaqueIdNeverTheNameOrItsSlug() {
        val route = com.rokid.context.phone.ui.list.listView(ListKind.PERSON_PHOTOS, listOf(who))
        assertEquals(Routes.list(ListKind.PERSON_PHOTOS, listOf(who)), route)
        for (secret in listOf("asha", "Asha", "ASHA")) assertEquals(secret, false, route.contains(secret) || who.contains(secret))
        assertEquals(true, route.contains("c0ffee00-1111-4222-8333-444455556666"))
    }
}
