package com.rokid.context.data.models

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.rokid.context.ai.local.LocalModel
import com.rokid.context.ai.local.TextEngineAdmission
import com.rokid.context.ai.local.TextEngineFiles
import com.rokid.context.ai.local.TextEngineStatus
import com.rokid.context.work.LocalModelDownloadWorker
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

sealed interface LocalModelState {
    data object Absent : LocalModelState
    /** [fraction] is 0..1, or null before the first progress report. */
    data class Downloading(val fraction: Float?) : LocalModelState
    data object Ready : LocalModelState
    /** [message] is always one of the worker's fixed user-safe strings, never raw error text. */
    data class Failed(val message: String) : LocalModelState
}

/** Downloaded on-device models in filesDir/models (excluded from every backup), and their download work. */
class LocalModelStore(context: Context) {
    private val app = context.applicationContext
    private val workManager get() = WorkManager.getInstance(app)

    /** The primary file (the one a llama.cpp endpoint loads); bundles carry more in [LocalModel.files]. */
    fun fileFor(model: LocalModel): File = File(modelsDir(app), model.file)

    private fun allFiles(model: LocalModel): List<File> = model.files.map { File(modelsDir(app), it.file) }

    fun state(model: LocalModel): Flow<LocalModelState> =
        combine(workManager.getWorkInfosForUniqueWorkFlow(LocalModelDownloadWorker.uniqueName(model.id)), fileChanges, TextEngineAdmission.changes) { infos, _, _ ->
            // The text engine pair is Ready only when BOTH files verify (hashing runs off the caller's thread, once per file stamp); the other models keep the cheap "files are there" check.
            if (model.id == TextEngineFiles.CATALOG_ID) engineState(model, infos.lastOrNull()) else stateOf(model, infos.lastOrNull())
        }.distinctUntilChanged()

    private suspend fun engineState(model: LocalModel, info: WorkInfo?): LocalModelState = withContext(Dispatchers.IO) {
        when (val st = TextEngineFiles(modelsDir(app)).status()) {
            is TextEngineStatus.Ready -> LocalModelState.Ready
            is TextEngineStatus.Invalid -> LocalModelState.Failed(MSG_ENGINE_INVALID)
            TextEngineStatus.Missing -> stateOf(model, info).takeUnless { it == LocalModelState.Ready } ?: LocalModelState.Absent
        }
    }

    /** One download per model: a second request while one is queued or running is a no-op (KEEP). */
    fun enqueue(model: LocalModel, allowMetered: Boolean) = enqueue(model, allowMetered, ExistingWorkPolicy.KEEP)

    /**
     * The "Allow mobile data" switch for a download already queued or running (with "I'm abroad" on it stays Wi-Fi only): it is replaced by one with the new
     * network constraint (the stopped worker lets go of the .part first, and the new one resumes it). With nothing
     * queued, or the same constraint already, nothing happens. Never blocks the caller.
     */
    fun setAllowMetered(model: LocalModel, allowMetered: Boolean) {
        val infos = workManager.getWorkInfosForUniqueWork(LocalModelDownloadWorker.uniqueName(model.id))
        infos.addListener({
            val wanted = networkType(allowMetered)
            val live = runCatching { infos.get() }.getOrNull().orEmpty().filter { !it.state.isFinished }
            if (live.isNotEmpty() && live.any { it.constraints.requiredNetworkType != wanted }) enqueue(model, allowMetered, ExistingWorkPolicy.REPLACE)
        }, Runnable::run)
    }

    /**
     * Re-applies the network constraint of every queued or RUNNING download of [models] from the CURRENT settings: "I'm abroad" ON makes it Wi-Fi only (UNMETERED), OFF gives back what the user chose
     * with "Allow mobile data" (NOT_ROAMING when allowed). A replaced running worker is cancelled by WorkManager (the .part stays, the new work resumes it with a Range request once the network fits).
     * Called when the abroad switch changes and at every app start (a restart with abroad ON). Never blocks the caller.
     */
    fun reevaluate(models: List<LocalModel> = com.rokid.context.ai.local.LocalModels.all) {
        val allowed = try { app.getSharedPreferences(APP_CONFIG, Context.MODE_PRIVATE).getBoolean(KEY_ALLOW_METERED, false) } catch (e: Exception) { false }
        models.forEach { setAllowMetered(it, allowed) }
    }

    /** The download guard of the worker: replace the work with a Wi-Fi-only one (a fresh request: no attempt is consumed, WorkManager waits for the network). */
    internal fun waitForWifi(model: LocalModel) = enqueue(model, false, ExistingWorkPolicy.REPLACE)

    private fun enqueue(model: LocalModel, allowMetered: Boolean, policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<LocalModelDownloadWorker>()
            .setInputData(workDataOf(LocalModelDownloadWorker.KEY_MODEL_ID to model.id))
            // G14 (MVP section 14.1): a download also pauses while the battery is low and resumes from its .part after.
            .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType(allowMetered)).setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(LocalModelDownloadWorker.uniqueName(model.id), policy, request)
    }

    /**
     * Roaming data saver: "Allow mobile data" never means roaming (model files are tens to hundreds of MB), and it never means mobile data while "I'm abroad" is on either: a local foreign SIM does not report roaming,
     * so Android alone cannot tell. Fail closed: an unreadable switch counts as abroad.
     */
    private fun networkType(allowMetered: Boolean) = if (allowMetered && !abroad(app)) NetworkType.NOT_ROAMING else NetworkType.UNMETERED

    /** Stops the download; the .part stays so a later Download resumes it. */
    fun cancel(model: LocalModel) {
        workManager.cancelUniqueWork(LocalModelDownloadWorker.uniqueName(model.id))
    }

    /** Cancels any download, then removes the model file and its .part. Callers unbind EMBED first. */
    fun delete(model: LocalModel) {
        cancel(model)
        // Repair of the text engine removes ITS two files only (never the GGUF anchor: another catalog entry).
        if (model.id == TextEngineFiles.CATALOG_ID) { TextEngineFiles(modelsDir(app)).removeEngineFiles(); fileChanges.update { it + 1 }; return }
        for (f in allFiles(model)) {
            f.delete()
            LocalModelDownloadWorker.partFile(f).delete()
        }
        fileChanges.update { it + 1 }
    }

    private fun stateOf(model: LocalModel, info: WorkInfo?): LocalModelState {
        if (allFiles(model).all { it.isFile }) return LocalModelState.Ready
        return when (info?.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED ->
                LocalModelState.Downloading(info.progress.getFloat(LocalModelDownloadWorker.KEY_PROGRESS, -1f).takeIf { it >= 0f })
            WorkInfo.State.FAILED ->
                LocalModelState.Failed(info.outputData.getString(LocalModelDownloadWorker.KEY_MESSAGE) ?: LocalModelDownloadWorker.MSG_FAILED)
            else -> LocalModelState.Absent
        }
    }

    companion object {
        /** The text engine files are there but wrong (Repair = Download again). */
        const val MSG_ENGINE_INVALID = "Files didn't verify \u2014 download again"
        private const val TAG = "local_model"
        /** The "Allow mobile data" choice lives in the app's config prefs (written by the Local models page). */
        const val APP_CONFIG = "app_config"
        const val KEY_ALLOW_METERED = "local_models_allow_metered"
        /** Bumped on delete, so every store's [state] re-reads the disk. */
        private val fileChanges = MutableStateFlow(0)

        /** The "I'm abroad" switch of the data saver (true when it cannot be read). */
        internal fun abroad(context: Context): Boolean = try { com.rokid.context.ai.datasaver.DataSaverStore.of(context).settings.value.abroad } catch (e: Exception) { true }

        fun modelsDir(context: Context): File = File(context.applicationContext.filesDir, "models")
    }
}
