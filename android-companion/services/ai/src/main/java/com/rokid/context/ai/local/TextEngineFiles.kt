package com.rokid.context.ai.local

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Whether the ONNX text engine pair (model + vocabulary) can be opened right now. Fixed tokens only. */
sealed interface TextEngineStatus {
    /** Both files verified against the pinned lengths and digests. */
    class Ready(val assets: VerifiedTextAssets) : TextEngineStatus
    /** At least one of the two files is not there. */
    data object Missing : TextEngineStatus
    /** A file is there and is wrong ([file] = "model" or "vocab"): Repair is offered. */
    class Invalid(val file: String, val reason: OnnxTextAssetsException.Reason) : TextEngineStatus
}

/** What one [TextEngineFiles.importIncoming] run did. */
sealed interface ImportResult {
    /** Nothing in `incoming/` and nothing staged. */
    data object NothingIncoming : ImportResult
    /** The pair was published (or an interrupted publication was finished). */
    data object Published : ImportResult
    /** A file was refused and stays where it is; nothing was published. */
    class Refused(val file: String, val reason: OnnxTextAssetsException.Reason) : ImportResult
}

/** "The ONNX text files changed": asked to re-read the engine state (a verified download, adb discovery, a delete). */
object TextEngineAdmission {
    private val tick = MutableStateFlow(0)
    val changes: StateFlow<Int> = tick.asStateFlow()
    fun notifyChanged() { tick.update { it + 1 } } // atomic: concurrent publishers never overwrite an increment

    /**
     * Codex P2-3: every change from the one that has ALREADY happened (a publication that finished before the collector attached is delivered at subscription) onwards. The initial 0 is "nothing changed yet", so the
     * start does not wake anything by itself; the old `changes.drop(1)` threw an already advanced value away.
     */
    val wakes: Flow<Int> get() = tick.filter { it != 0 }

    /** The last adb import that was REFUSED (a wrong or same-size file stays in `incoming/`); shown on the ONNX row until a publication or Repair clears it. */
    @Volatile var refusal: ImportResult.Refused? = null
}

/**
 * The ONNX text engine files of `filesDir/models` and the importer that publishes a pair pushed over adb (D7c C3).
 *
 * Import contract:
 *  1. Only the two EXACT names of [OnnxTextAssets] are looked at, in `models/incoming/` (app-owned copies; nothing else is ever read or deleted there).
 *  2. Every candidate is hashed where it lies (length + SHA-256, streamed, the stamp must not change while it is hashed). A wrong file stays where it is and nothing is published.
 *  3. Only a verified PAIR is published: the incoming files are renamed to `<name>.staged` (a rename keeps the bytes and time that were hashed, the stamp is checked again), then the vocabulary and the
 *     model are renamed to their final names, vocabulary first. The verdict follows the bytes ([OnnxTextAssets.adoptModel]), so there is ONE verified generation for importer, downloader, cache and session.
 *  4. A run that finds `.staged` files finishes the publication (a crash between the renames loses nothing). The GGUF anchor is never touched here.
 *
 * Install note (debuggable build; the exact commands, nothing is run by the app):
 * ```
 * adb push nomic-embed-text-v1.5.model_quantized.onnx nomic-embed-text-v1.5.vocab.txt /data/local/tmp/
 * adb shell run-as com.rokid.context mkdir -p files/models/incoming
 * adb shell "cat /data/local/tmp/nomic-embed-text-v1.5.model_quantized.onnx | run-as com.rokid.context sh -c 'cat > files/models/incoming/nomic-embed-text-v1.5.model_quantized.onnx'"
 * adb shell "cat /data/local/tmp/nomic-embed-text-v1.5.vocab.txt | run-as com.rokid.context sh -c 'cat > files/models/incoming/nomic-embed-text-v1.5.vocab.txt'"
 * adb shell rm /data/local/tmp/nomic-embed-text-v1.5.*
 * ```
 */
class TextEngineFiles(
    val modelsDir: File,
    private val assets: OnnxTextAssets = OnnxTextAssets.shared,
    /** The publication rename; a test seam (a crash between the two renames). */
    private val move: (File, File) -> Unit = { from, to -> Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) },
) {
    val model: File get() = File(modelsDir, OnnxTextAssets.MODEL_FILE)
    val vocab: File get() = File(modelsDir, OnnxTextAssets.VOCAB_FILE)
    private val incomingDir: File get() = File(modelsDir, INCOMING)
    private fun incoming(name: String) = File(incomingDir, name)
    private fun staged(name: String) = File(modelsDir, name + STAGED)

    /** The pair as it is now: verified, missing, or wrong. Hashing runs off the caller's thread and is cached per file stamp. */
    suspend fun status(): TextEngineStatus {
        if (!model.isFile || !vocab.isFile) return TextEngineStatus.Missing
        return try { TextEngineStatus.Ready(assets.verify(model, vocab)) } catch (e: OnnxTextAssetsException) { TextEngineStatus.Invalid(e.file, e.reason) }
    }

    /** The verified pair, or null when anything is missing or wrong. */
    suspend fun verified(): VerifiedTextAssets? = (status() as? TextEngineStatus.Ready)?.assets

    suspend fun importIncoming(): ImportResult = lock.withLock {
        importLocked().also { r ->
            when (r) {
                is ImportResult.Refused -> { TextEngineAdmission.refusal = r; TextEngineAdmission.notifyChanged() }
                ImportResult.Published -> TextEngineAdmission.refusal = null
                ImportResult.NothingIncoming -> Unit
            }
        }
    }

    private suspend fun importLocked(): ImportResult {
        // A candidate is the file that arrived (incoming wins over an older staged copy), else the staged one of an interrupted run, else the published one.
        val srcModel = pick(OnnxTextAssets.MODEL_FILE)
        val srcVocab = pick(OnnxTextAssets.VOCAB_FILE)
        if (srcModel.arrived == null && srcVocab.arrived == null) return ImportResult.NothingIncoming
        val m = srcModel.arrived ?: model
        val v = srcVocab.arrived ?: vocab
        if (!m.isFile) return ImportResult.Refused("model", OnnxTextAssetsException.Reason.MISSING)
        if (!v.isFile) return ImportResult.Refused("vocab", OnnxTextAssetsException.Reason.MISSING)
        val mStamp = OnnxTextAssets.Stamp.of(m); val vStamp = OnnxTextAssets.Stamp.of(v)
        try { assets.verify(m, v) } catch (e: OnnxTextAssetsException) { return ImportResult.Refused(e.file, e.reason) }
        if (OnnxTextAssets.Stamp.of(m) != mStamp || OnnxTextAssets.Stamp.of(v) != vStamp) return ImportResult.Refused("model", OnnxTextAssetsException.Reason.CHANGED)
        // Stage what arrived (a rename keeps the hashed bytes and time), then publish the pair, vocabulary first.
        val sm = staged(OnnxTextAssets.MODEL_FILE); val sv = staged(OnnxTextAssets.VOCAB_FILE)
        if (srcModel.fromIncoming) move(m, sm)
        if (srcVocab.fromIncoming) move(v, sv)
        val pm = if (srcModel.arrived != null) sm else null; val pv = if (srcVocab.arrived != null) sv else null
        if (pm != null && OnnxTextAssets.Stamp.of(pm) != mStamp) { pm.delete(); return ImportResult.Refused("model", OnnxTextAssetsException.Reason.CHANGED) }
        if (pv != null && OnnxTextAssets.Stamp.of(pv) != vStamp) { pv.delete(); return ImportResult.Refused("vocab", OnnxTextAssetsException.Reason.CHANGED) }
        if (pv != null) { move(pv, vocab); assets.adoptVocab(v, vStamp, vocab) }
        if (pm != null) { move(pm, model); assets.adoptModel(m, mStamp, model) }
        TextEngineAdmission.notifyChanged()
        return ImportResult.Published
    }

    private class Pick(val arrived: File?, val fromIncoming: Boolean)

    private fun pick(name: String): Pick {
        val i = incoming(name)
        if (i.isFile) return Pick(i, true)
        val s = staged(name)
        return if (s.isFile) Pick(s, false) else Pick(null, false)
    }

    /**
     * Repair of the TEXT ENGINE only: removes the two engine files and their temporary copies. Never the GGUF (the anchor) or the vision model: they are other
     * catalog entries. Callers cancel the download first.
     */
    fun removeEngineFiles() {
        for (n in listOf(OnnxTextAssets.MODEL_FILE, OnnxTextAssets.VOCAB_FILE)) {
            File(modelsDir, n).delete(); staged(n).delete(); File(modelsDir, "$n.part").delete()
            incoming(n).delete() // Repair clears a refused candidate too (only the two exact engine names)
        }
        TextEngineAdmission.refusal = null
        TextEngineAdmission.notifyChanged()
    }

    companion object {
        const val INCOMING = "incoming"
        const val STAGED = ".staged"
        private val lock = Mutex()

        /** Catalog id of the separate, non-bindable entry. */
        const val CATALOG_ID = "nomic-embed-text-onnx-v1.5"
    }
}
