package com.rokid.context.orchestration

import com.rokid.context.ai.local.TextEngineFiles
import com.rokid.context.ai.local.TextEngineStatus
import com.rokid.context.memory.EmbeddingSpaces
import com.rokid.context.memory.db.SpaceState

/** The "Use ONNX text engine" button of the Local models page. */
sealed interface TextEngineButtonState {
    /** Enabled: [pendingMemories] memories will be re-embedded on the charger. */
    class Enabled(val pendingMemories: Int) : TextEngineButtonState
    /** Disabled with a fixed [reason] shown beside it. */
    class Disabled(val reason: Reason) : TextEngineButtonState
    /** Not shown at all: no on-device Nomic embedding is bound. */
    data object Hidden : TextEngineButtonState

    enum class Reason(val text: String) {
        FILES_MISSING("files missing"),
        FILES_INVALID("files don't verify"),
        ALREADY_DONE("already done"),
        BUILDING("an index build is running"),
        IMPORT_REFUSED("the pushed files were refused (wrong size or checksum): use Repair"),
        /** The migration stopped because its files disappeared or stopped verifying. */
        NEEDS_REPAIR("the text engine files are missing or invalid: use Repair"),
    }
}

/** What the button needs, so the decision is testable without Android. */
object TextEngineButton {
    /**
     * ENABLED ONLY WHEN the serving Nomic space's stored fingerprint differs from the ONNX one AND the pair verifies. [stored] null = no serving space or no Nomic binding (Hidden). [onnx] is the fingerprint the ONNX
     * engine would have for the bound endpoint.
     */
    fun decide(stored: String?, onnx: String?, files: TextEngineStatus, buildingExists: Boolean, pending: Int, refused: Boolean = false): TextEngineButtonState = when {
        stored == null || onnx == null -> TextEngineButtonState.Hidden
        stored == onnx -> TextEngineButtonState.Disabled(TextEngineButtonState.Reason.ALREADY_DONE)
        files is TextEngineStatus.Missing && refused -> TextEngineButtonState.Disabled(TextEngineButtonState.Reason.IMPORT_REFUSED)
        files is TextEngineStatus.Missing -> TextEngineButtonState.Disabled(TextEngineButtonState.Reason.FILES_MISSING)
        files is TextEngineStatus.Invalid -> TextEngineButtonState.Disabled(TextEngineButtonState.Reason.FILES_INVALID)
        buildingExists -> TextEngineButtonState.Disabled(TextEngineButtonState.Reason.BUILDING)
        else -> TextEngineButtonState.Enabled(pending)
    }

    /** Reads the facts (importing a pair pushed over adb first) and decides. */
    suspend fun state(spaces: EmbeddingSpaces, files: TextEngineFiles, target: suspend () -> RespecTarget?): TextEngineButtonState {
        files.importIncoming()
        val cur = spaces.current()?.takeIf { it.state == SpaceState.ACTIVE || it.state == SpaceState.STALE }
        val t = target()
        val matches = cur != null && t != null && com.rokid.context.ai.embed.EmbeddingSpec.fromConfig(cur.configJson)?.let { it.endpointId == t.endpointId && it.model == t.model } == true
        val stored = cur?.fingerprint.takeIf { matches }
        suspend fun args(pending: Int): TextEngineButtonState = decide(stored, t?.embedder?.fingerprint, files.status(), spaces.building() != null, pending, refused = com.rokid.context.ai.local.TextEngineAdmission.refusal != null)
        // Only an ENABLED button needs the count for its confirm dialog (and only the eligible total, not the two-count progress snapshot).
        val first = args(0)
        return if (first is TextEngineButtonState.Enabled && cur != null) args(spaces.eligibleCount()) else first
    }

    /** "about N min": the estimate behind the confirm text (a charger re-embeds roughly 1,200 memories a minute; the message shows the real count). */
    fun minutes(pending: Int): Int = ((pending + 1_199) / 1_200).coerceAtLeast(1)
}
