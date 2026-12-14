package com.rokid.context.phone.ui.preview

import com.rokid.context.core.ui.components.BoxFraction
import com.rokid.context.phone.ui.Fixtures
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
    private fun data(boxes: Map<Pair<String, String>, BoxFraction>): ActivityData = object : ActivityData by FakeActivityData(frames = frames) {
        override suspend fun personBoxes(token: String, frameIds: List<String>) = boxes.filterKeys { it.first == token && it.second in frameIds }.mapKeys { it.key.second }
    }
    private val today = LocalDate.of(2026, 12, 14)
    private fun source(d: ActivityData, ids: List<String>, opened: MutableList<String> = mutableListOf()) = RecordListSource(ListKind.PERSON_PHOTOS, ids, d, { Fixtures.ZONE }, { today }, onPreview = { opened += it })

    @Test fun eachRowShowsThePhotoWithThatPersonsBoxNewestFirst() = runBlocking {
        val b1 = BoxFraction(0.1f, 0.2f, 0.3f, 0.4f); val b2 = BoxFraction(0.5f, 0.5f, 0.2f, 0.2f)
        val items = source(data(mapOf(("person:asha" to "f1") to b1, ("person:asha" to "f2") to b2)), listOf("asha~f1", "asha~f2")).load()
        assertEquals(listOf("f2", "f1"), items.map { it.id })
        assertEquals("/p/f2.jpg", items[0].photo!!.path); assertEquals(b2, items[0].photo!!.box); assertEquals(b1, items[1].photo!!.box)
    }

    @Test fun anotherPersonsBoxIsNeverDrawn() = runBlocking {
        val items = source(data(mapOf(("person:ravi" to "f1") to BoxFraction(0.1f, 0.1f, 0.2f, 0.2f))), listOf("asha~f1")).load()
        assertNotNull(items.single().photo); assertNull(items.single().photo!!.box)
    }

    @Test fun aTapOpensThePhotoLikeAnyFrame() = runBlocking {
        val opened = mutableListOf<String>(); val src = source(data(emptyMap()), listOf("asha~f1"), opened)
        src.actionFor(src.load().single())!!.run { }
        assertEquals(listOf("frame:f1"), opened)
    }

    @Test fun aPlainFrameIdStillLoadsWithoutABox() = runBlocking {
        assertNull(source(data(emptyMap()), listOf("f1")).load().single().photo!!.box)
    }

    @Test fun anEmptyListSaysSo() = runBlocking {
        val src = source(data(emptyMap()), emptyList()); assertEquals(emptyList<Any>(), src.load()); assertEquals(ListKind.PERSON_PHOTOS.empty, src.emptyText)
    }
}
