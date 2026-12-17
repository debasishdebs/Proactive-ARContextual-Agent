package com.rokid.context.phone.ui.list

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.memory.MemoryGraph
import com.rokid.context.phone.ui.Fixtures
import com.rokid.context.phone.ui.Fixtures.TODAY
import com.rokid.context.phone.ui.TestGraph
import com.rokid.context.phone.ui.activity.Period
import com.rokid.context.phone.ui.preview.ActivityData
import com.rokid.context.phone.ui.preview.FakeActivityData
import com.rokid.context.phone.ui.preview.RepoActivityData
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/** The date and time filter of the common list: applied in the query, kept across a rotation or process death, and composed with the period. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class ListFilterViewModelTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var graph: MemoryGraph
    private val vms = mutableListOf<ListViewModel>()
    @Before fun setUp() { graph = TestGraph.fresh(ctx) }
    @After fun tearDown() { vms.forEach { it.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }; TestGraph.close(ctx) }

    private fun vm(saved: SavedStateHandle = SavedStateHandle(), scope: ListScope? = ListScope(Period.TODAY, TODAY)): ListViewModel {
        val data = RepoActivityData(graph.timeline, graph.asks, graph.nudges, graph.marks, { Fixtures.ZONE }, tableChanges = { t -> graph.db.tableChanges(*t) })
        return ListViewModel(ListKind.ANSWERS, emptyList(), scope, data, { Fixtures.ZONE }, { TODAY }, saved).also { vms += it }
    }
    private fun until(cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!cond()) { org.robolectric.shadows.ShadowLooper.idleMainLooper(); if (cond()) return; check(System.currentTimeMillis() < end) { "condition not met" }; Thread.sleep(20) }
    }
    private fun ListViewModel.ids(): Set<String> = source.pane.value.rows.map { it.id }.toSet()
    private fun ListViewModel.loaded() = until { source.pane.value.loaded }
    private fun at(h: Int, m: Int = 0): LocalDateTime = TODAY.atTime(h, m)
    /** Asks at 08:00, 09:00, 09:30, 10:00 and 18:00. */
    private fun seed() = runBlocking {
        for ((id, t) in listOf("a8" to Fixtures.at(TODAY, 8), "a9" to Fixtures.at(TODAY, 9), "a930" to Fixtures.at(TODAY, 9, 30), "a10" to Fixtures.at(TODAY, 10), "a18" to Fixtures.at(TODAY, 18))) graph.asks.upsert(Fixtures.ask(id, t))
    }

    @Test fun noFilterShowsEverythingInThePeriod() {
        seed(); val v = vm(); v.loaded()
        assertEquals(setOf("a8", "a9", "a930", "a10", "a18"), v.ids()); assertNull(v.filter.value)
    }

    @Test fun applyingARangeShowsOnlyItemsInsideAndClearingBringsThemBack() {
        seed(); val v = vm(); v.loaded()
        assertTrue(v.applyFilter(at(9), at(10)))
        until { v.source.pane.value.loaded && v.ids() == setOf("a9", "a930", "a10") }
        v.clearFilter()
        until { v.ids().size == 5 }
        assertNull(v.filter.value)
    }

    @Test fun theEndMinuteItselfIsIncludedButNotTheNext() {
        seed(); val v = vm(); v.loaded()
        v.applyFilter(at(9), at(9, 30))
        until { v.ids() == setOf("a9", "a930") }
        v.applyFilter(at(9), at(9, 29))
        until { v.ids() == setOf("a9") }
    }

    @Test fun aStartAfterTheEndIsRefusedAndTheListIsUnchanged() {
        seed(); val v = vm(); v.loaded()
        assertFalse(v.applyFilter(at(11), at(9)))
        assertNull(v.filter.value); assertEquals(5, v.ids().size)
    }

    @Test fun aRangeWithNothingInItGivesAnEmptyLoadedList() {
        seed(); val v = vm(); v.loaded()
        v.applyFilter(at(12), at(13))
        until { v.source.pane.value.loaded && v.ids().isEmpty() }
    }

    @Test fun aRangeOutsideThePeriodIsEmpty() {
        seed(); val v = vm(); v.loaded()
        v.applyFilter(TODAY.plusDays(3).atTime(0, 0), TODAY.plusDays(3).atTime(23, 59))
        until { v.source.pane.value.loaded && v.ids().isEmpty() }
    }

    @Test fun theFilterSurvivesANewViewModelOverTheSameSavedState() {
        seed(); val saved = SavedStateHandle(); val a = vm(saved); a.loaded()
        a.applyFilter(at(9), at(10))
        until { a.ids() == setOf("a9", "a930", "a10") }
        val b = vm(SavedStateHandle(mapOf(ListViewModel.KEY_FILTER to saved.get<String>(ListViewModel.KEY_FILTER))))
        b.loaded()
        assertEquals(a.filter.value, b.filter.value)
        until { b.ids() == setOf("a9", "a930", "a10") }
    }

    private fun fakeVm(kind: ListKind, ids: List<String>, data: ActivityData, saved: SavedStateHandle = SavedStateHandle()) =
        ListViewModel(kind, ids, null, data, { Fixtures.ZONE }, { TODAY }, saved).also { vms += it }
    private fun ListViewModel.rows(): List<String> = runBlocking { source.load() }.map { it.id }
    private val a9 = Fixtures.at(TODAY, 9); private val a14 = Fixtures.at(TODAY, 14); private val other = Fixtures.at(TODAY.minusDays(3), 9)

    @Test fun aListOverIdsWhoseDataCannotBeWindowedHasNoCalendar() {
        val v = fakeVm(ListKind.ANSWERS, listOf("x"), FakeActivityData(asks = listOf(Fixtures.ask("x", a9))))
        assertFalse(v.canFilter); assertFalse(v.applyFilter(at(9), at(10))); assertNull(v.filter.value)
    }

    @Test fun aRangeAppliesInsideASmallSetOfIdsOfEveryKindThatHasATime() {
        val data = FakeActivityData(
            mems = listOf(Fixtures.memory("m1", "in", a9), Fixtures.memory("m2", "out", other)), frames = listOf(Fixtures.frame("f1", a9), Fixtures.frame("f2", other)),
            asks = listOf(Fixtures.ask("q1", a9), Fixtures.ask("q2", other)), nudges = listOf(Fixtures.nudge("n1", a9), Fixtures.nudge("n2", other)), windowable = true,
        )
        for ((kind, ids) in listOf(ListKind.MOMENTS to listOf("m1", "m2"), ListKind.MEMORIES to listOf("m1", "m2"), ListKind.FRAMES to listOf("f1", "f2"), ListKind.ANSWERS to listOf("q1", "q2"), ListKind.NUDGES to listOf("n1", "n2"))) {
            val v = fakeVm(kind, ids, data)
            assertTrue("$kind", v.canFilter); assertEquals("$kind", 2, v.rows().size)
            assertTrue(v.applyFilter(TODAY.atStartOfDay(), TODAY.atTime(23, 59)))
            assertEquals("$kind", listOf(ids[0]), v.rows())
            v.clearFilter()
            assertEquals("$kind", 2, v.rows().size); assertNull(v.filter.value)
        }
    }

    @Test fun theRangeOfASmallSetIsKeptAcrossANewViewModelAndSortsStillWork() {
        val data = FakeActivityData(asks = listOf(Fixtures.ask("q1", a9), Fixtures.ask("q2", a14), Fixtures.ask("q3", other)), windowable = true)
        val saved = SavedStateHandle(); val a = fakeVm(ListKind.ANSWERS, listOf("q1", "q2", "q3"), data, saved)
        a.applyFilter(at(10), at(23, 59))
        assertEquals(listOf("q2"), a.rows())
        val b = fakeVm(ListKind.ANSWERS, listOf("q1", "q2", "q3"), data, SavedStateHandle(mapOf(ListViewModel.KEY_FILTER to saved.get<String>(ListViewModel.KEY_FILTER))))
        assertEquals(a.filter.value, b.filter.value); assertEquals(listOf("q2"), b.rows())
    }

    @Test fun aPersonsPhotosAreCutByTheirPhotoTime() {
        val id = com.rokid.context.work.frames.detect.PersonPhotoIds.of("c0ffee00-1111-4222-8333-444455556666")
        val base = FakeActivityData(frames = listOf(Fixtures.frame("f1", a9), Fixtures.frame("f2", other)), windowable = true)
        val data = object : ActivityData by base {
            override suspend fun personPhotos(personId: String) = listOf(com.rokid.context.work.frames.detect.PersonPhotoRef("f1", null), com.rokid.context.work.frames.detect.PersonPhotoRef("f2", null))
        }
        val v = fakeVm(ListKind.PERSON_PHOTOS, listOf(id), data)
        assertTrue(v.canFilter); assertEquals(listOf("f1", "f2"), v.rows())
        v.applyFilter(TODAY.atStartOfDay(), TODAY.atTime(23, 59))
        assertEquals(listOf("f1"), v.rows())
    }
}
