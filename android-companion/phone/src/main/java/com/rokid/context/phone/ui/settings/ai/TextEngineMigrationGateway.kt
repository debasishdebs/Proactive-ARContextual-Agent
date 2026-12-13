package com.rokid.context.phone.ui.settings.ai

import com.rokid.context.orchestration.RespecStatus
import com.rokid.context.orchestration.TextEngineButtonState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** What the Local models page needs for the one-time "Use ONNX text engine" button (D7c C5). */
interface TextEngineMigrationGateway {
    /** The state of the button; reading it first imports a pair pushed over adb. */
    suspend fun button(): TextEngineButtonState
    /** Runs the one-time switch; the status says what happened (nothing changes unless DONE). */
    suspend fun migrate(): RespecStatus
    /** Fires when the engine files appear or change (a verified download, an import, a Repair), so the page re-reads [button]. */
    val changes: Flow<Unit> get() = emptyFlow()
    /** D7c: the "Rebuilding the search index: embedding memories N of M (P %) - running / waiting for charger" line, null when no re-embedding runs. Polled (5 s, two DB counts) only while collected. */
    val progressLine: Flow<String?> get() = kotlinx.coroutines.flow.flowOf(null)

    /** No on-device engine (tests, previews): no button. */
    object None : TextEngineMigrationGateway {
        override suspend fun button(): TextEngineButtonState = TextEngineButtonState.Hidden
        override suspend fun migrate() = RespecStatus.NOT_APPLICABLE
    }
}
