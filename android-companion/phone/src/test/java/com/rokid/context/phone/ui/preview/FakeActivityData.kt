package com.rokid.context.phone.ui.preview

import com.rokid.context.memory.db.AskEntity
import com.rokid.context.memory.db.FrameEntity
import com.rokid.context.memory.db.MemoryEntity
import com.rokid.context.memory.db.NudgeEntity
import com.rokid.context.phone.ui.activity.MarkRowUi
import java.time.LocalDate

/** A fixed set of rows behind [ActivityData], for the presenter and screen tests. */
class FakeActivityData(
        val mems: List<MemoryEntity> = emptyList(), val frames: List<FrameEntity> = emptyList(), val marks: List<MarkRowUi> = emptyList(),
        var asks: List<AskEntity> = emptyList(), val nudges: List<NudgeEntity> = emptyList(),
        val scenes: List<com.rokid.context.memory.SceneCard> = emptyList(), val members: Map<String, List<com.rokid.context.memory.SceneMember>> = emptyMap(),
        /** True answers [canWindow] and [timesOf] like production, so a list over ids can be read inside a date range. */
        val windowable: Boolean = false,
    ) : ActivityData {
        override suspend fun memories(ids: List<String>) = mems.filter { it.id in ids }
        override suspend fun frames(ids: List<String>) = frames.filter { it.id in ids }
        override suspend fun marks(ids: List<String>) = marks.filter { it.labelId in ids }
        /** Set to hold the next [asks] read open (a slow load); each read takes the gate present when it starts. */
        var asksGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        override suspend fun asks(ids: List<String>): List<AskEntity> { val snapshot = asks; asksGate?.await(); return snapshot.filter { it.id in ids } }
        override suspend fun nudges(ids: List<String>) = nudges.filter { it.id in ids }
        override suspend fun scenes(ids: List<String>) = scenes.filter { it.scene.sceneId in ids }
        override suspend fun sceneMembers(sceneId: String) = members[sceneId].orEmpty()
        override fun canWindow(kind: com.rokid.context.phone.ui.list.ListKind) = windowable
        override suspend fun timesOf(kind: com.rokid.context.phone.ui.list.ListKind, ids: List<String>): Map<String, Long> = when (kind) {
            com.rokid.context.phone.ui.list.ListKind.FRAMES -> frames.associate { it.id to it.ts }
            com.rokid.context.phone.ui.list.ListKind.MEMORIES, com.rokid.context.phone.ui.list.ListKind.MOMENTS -> mems.associate { it.id to it.createdAt }
            com.rokid.context.phone.ui.list.ListKind.ANSWERS -> asks.associate { it.id to it.ts }
            com.rokid.context.phone.ui.list.ListKind.NUDGES -> nudges.associate { it.id to it.ts }
            com.rokid.context.phone.ui.list.ListKind.MARKS -> marks.associate { it.labelId to it.atMs }
            com.rokid.context.phone.ui.list.ListKind.SCENES -> scenes.associate { it.scene.sceneId to it.scene.startMs }
            com.rokid.context.phone.ui.list.ListKind.PERSON_PHOTOS -> emptyMap()
        }.filterKeys { it in ids }
        /** Emit to say the item changed (the previewer reads it again). */
    val changed = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(replay = 1).also { it.tryEmit(Unit) }
    override fun changes(ref: PreviewRef) = changed
    override suspend fun dayFrames(date: LocalDate) = frames.sortedBy { it.ts }
    }
