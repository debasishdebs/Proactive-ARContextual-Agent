package com.rokid.context.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** v1.31: UNDO_MARK must not break an older peer (lesson of the MARK review: an unknown enum value in the legacy field made an old build drop the whole pc_settings, safety flags included). */
class UndoMarkWireTest {
    @Serializable enum class OldGesture { TAP, DOUBLE_TAP, SWIPE_FORWARD, SWIPE_BACK }
    @Serializable enum class OldAction { ASK, PAUSE_RESUME, NEXT_PAGE, PREV_PAGE, DISMISS, NONE }
    @Serializable data class OldSettings(val v: Int = 1, val gestures: Map<OldGesture, OldAction> = emptyMap(), val verbosity: Verbosity = Verbosity.MEDIUM, val zoneApproach: Boolean = false, val zoneEnforce: Boolean = false)

    /** New phone to old glasses: the legacy field carries NONE, the full value travels in gesturesV2, nothing else is lost. */
    @Test fun undoMarkIsNoneInTheLegacyFieldAndRealInV2() {
        val map = GestureDefaults.map + (Gesture.SWIPE_FORWARD to GestureAction.UNDO_MARK) + (Gesture.SWIPE_BACK_LONG to GestureAction.UNDO_MARK)
        val s = HudSettings(verbosity = Verbosity.MAX, zoneApproach = true, zoneEnforce = true).withGestures(map)
        val old = Wire.json.decodeFromString<OldSettings>(Wire.encode(s))
        assertTrue(old.zoneApproach && old.zoneEnforce); assertEquals(Verbosity.MAX, old.verbosity)
        assertEquals(OldAction.NONE, old.gestures[OldGesture.SWIPE_FORWARD])
        assertTrue(Wire.encode(s).contains("\"SWIPE_BACK_LONG\":\"UNDO_MARK\""))
        assertEquals(map, assertIs<Decoded.Ok<HudSettings>>(Wire.decode<HudSettings>(Wire.encode(s))).value.gestureMap())
        // a caller that skipped withGestures is still made safe by the serializer
        assertTrue(runCatching { Wire.json.decodeFromString<OldSettings>(Wire.encode(HudSettings(gestures = mapOf(Gesture.TAP to GestureAction.UNDO_MARK)))) }.isSuccess)
    }

    /** Old phone to new glasses, and an even newer value: unknown strings are ignored, UNDO_MARK in the old field text reads as NONE-or-itself without dropping the rest. */
    @Test fun unknownStringsAreIgnoredAndTheRestSurvives() {
        val s = assertIs<Decoded.Ok<HudSettings>>(Wire.decode<HudSettings>("""{"v":1,"gesturesV2":{"SWIPE_BACK_LONG":"UNDO_MARK","SWIPE_FORWARD_LONG":"UNDO_THE_FUTURE"},"gestures":{"TAP":"WARP"},"zoneEnforce":true}""")).value
        assertEquals(mapOf(Gesture.SWIPE_BACK_LONG to GestureAction.UNDO_MARK), s.gestureMap())
        assertTrue(s.zoneEnforce)
        val oldPhone = assertIs<Decoded.Ok<HudSettings>>(Wire.decode<HudSettings>("""{"v":1,"gestures":{"TAP":"UNDO_MARK","SWIPE_BACK":"DISMISS"}}""")).value
        assertEquals(GestureAction.UNDO_MARK, oldPhone.gestures[Gesture.TAP], "a new decoder reads its own value")
        assertEquals(GestureAction.PAUSE_RESUME, HudSettings().withGestures(mapOf(Gesture.DOUBLE_TAP to GestureAction.UNDO_MARK)).gestureMap()[Gesture.DOUBLE_TAP], "Double-tap stays fixed")
    }

    /** Defaults add nothing and nothing is assigned to UNDO_MARK. The new action is appended: the indices of the others do not move. */
    @Test fun defaultsAndOrderAreUnchanged() {
        assertTrue(GestureAction.UNDO_MARK !in GestureDefaults.map.values)
        assertEquals(HudSettings(), HudSettings().withGestures(GestureDefaults.map))
        assertEquals(listOf("ASK", "MARK", "PAUSE_RESUME", "NEXT_PAGE", "PREV_PAGE", "DISMISS", "NONE", "UNDO_MARK"), GestureAction.entries.map { it.name })
    }

    /** Codex P1: an s96 glasses build would turn Tap = Undo into Ask (mark, photo, microphone), so Tap and Double-tap never carry it: coerced on encode, ignored on decode. */
    @Test fun undoMarkIsSwipesOnly() {
        assertTrue(Gesture.entries.all { GestureDefaults.allowed(it, GestureAction.UNDO_MARK) == (it.name.startsWith("SWIPE")) })
        assertTrue(Gesture.entries.all { GestureDefaults.allowed(it, GestureAction.MARK) })
        val s = HudSettings().withGestures(GestureDefaults.map + (Gesture.TAP to GestureAction.UNDO_MARK) + (Gesture.DOUBLE_TAP to GestureAction.UNDO_MARK) + (Gesture.SWIPE_BACK to GestureAction.UNDO_MARK))
        val wire = Wire.encode(s)
        assertTrue(!wire.contains("\"TAP\":\"UNDO_MARK\"") && !wire.contains("\"DOUBLE_TAP\":\"UNDO_MARK\""), wire)
        assertEquals(GestureAction.ASK, s.gestureMap()[Gesture.TAP])
        assertEquals(GestureAction.UNDO_MARK, s.gestureMap()[Gesture.SWIPE_BACK])
        val got = assertIs<Decoded.Ok<HudSettings>>(Wire.decode<HudSettings>("""{"v":1,"gesturesV2":{"TAP":"UNDO_MARK","SWIPE_BACK":"UNDO_MARK"}}""")).value.gestureMap()
        assertEquals(GestureAction.ASK, got[Gesture.TAP], "the glasses keep Tap's default")
        assertEquals(GestureAction.UNDO_MARK, got[Gesture.SWIPE_BACK])
    }
}
