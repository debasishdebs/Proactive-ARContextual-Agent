package com.rokid.context.ai.embed.siglip

import android.content.Context
import com.rokid.context.ai.local.ModelFileVerifier
import java.io.File

/** Which model makes the photo vectors and encodes a question for them. Never mixed: each has its own space, and scores from two spaces are never compared. */
enum class PhotoSearchChoice { NOMIC, SIGLIP2 }

/** What the choice and the "these files were verified" stamps are kept in; [PrefsPhotoSearchStore] on the phone. */
interface PhotoSearchStore {
    /** The owner's explicit choice; null = never chosen (automatic). */
    fun choice(): PhotoSearchChoice?
    fun setChoice(choice: PhotoSearchChoice)
    /** `size:modified` of [file] when its sha256 last matched, else null. */
    fun stamp(file: String): String?
    fun setStamp(file: String, stamp: String?)
}

class InMemoryPhotoSearchStore(private var chosen: PhotoSearchChoice? = null) : PhotoSearchStore {
    private val stamps = HashMap<String, String>()
    override fun choice() = chosen
    override fun setChoice(choice: PhotoSearchChoice) { chosen = choice }
    @Synchronized override fun stamp(file: String): String? = stamps[file]
    @Synchronized override fun setStamp(file: String, stamp: String?) { if (stamp == null) stamps.remove(file) else stamps[file] = stamp }
}

/** Prefs file `photo_search_model`: per-device (the files and the index it points at do not travel), so excluded from backup and device transfer like the other model prefs. */
class PrefsPhotoSearchStore(context: Context) : PhotoSearchStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    override fun choice(): PhotoSearchChoice? = prefs.getString(KEY_CHOICE, null)?.let { n -> PhotoSearchChoice.values().firstOrNull { it.name == n } }
    override fun setChoice(choice: PhotoSearchChoice) { prefs.edit().putString(KEY_CHOICE, choice.name).apply() }
    override fun stamp(file: String): String? = prefs.getString("stamp_$file", null)
    override fun setStamp(file: String, stamp: String?) { prefs.edit().apply { if (stamp == null) remove("stamp_$file") else putString("stamp_$file", stamp) }.apply() }

    companion object { const val PREFS = "photo_search_model"; private const val KEY_CHOICE = "choice" }
}

/**
 * The "Photo search model" setting. SigLIP 2 is the default ONLY while its three files (vision, text, tokenizer) are present with the right size and a sha256 that matched; with no files, or after the owner picked
 * Nomic, the answer is [PhotoSearchChoice.NOMIC] and nothing behaves differently from before.
 *
 * [effective] never hashes (it runs on the Ask path): it trusts a stamp left by [verifyNow], which the index worker and the settings page call off the main path. A file whose size or modified time changed loses its stamp.
 */
class PhotoSearchModel(
    private val store: PhotoSearchStore,
    private val modelsDir: () -> File,
    private val verifyFile: (File, Long, String) -> Boolean = ModelFileVerifier::verify,
) {
    private class Part(val name: String, val bytes: Long, val sha256: String)

    /** The explicit choice, or null while it is automatic. */
    fun chosen(): PhotoSearchChoice? = store.choice()

    /** What the owner sees selected: the explicit choice, else the automatic one. */
    fun selected(): PhotoSearchChoice = store.choice() ?: if (filesReady()) PhotoSearchChoice.SIGLIP2 else PhotoSearchChoice.NOMIC

    /** What photo search uses right now: SIGLIP2 only when it is selected AND the files are ready. */
    fun effective(): PhotoSearchChoice = if (selected() == PhotoSearchChoice.SIGLIP2 && filesReady()) PhotoSearchChoice.SIGLIP2 else PhotoSearchChoice.NOMIC

    fun set(choice: PhotoSearchChoice) = store.setChoice(choice)

    /** All three files present with the right size and a remembered matching sha256 (no hashing here). */
    fun filesReady(): Boolean = parts.all { p -> val f = File(modelsDir(), p.name); f.isFile && f.length() == p.bytes && store.stamp(p.name) == stampOf(f) }

    /** Which files are present with the right size (the page's "files" line); says nothing about the sha256. */
    fun presence(): SigLipBundle.Presence = SigLipBundle.presence(modelsDir())

    /** Hashes any file whose stamp is missing or stale (a few seconds for the 380 MB set, once), and returns [filesReady]. Blocking: call it off the main thread. */
    fun verifyNow(): Boolean {
        for (p in parts) {
            val f = File(modelsDir(), p.name)
            val stamp = stampOf(f)
            if (!f.isFile || f.length() != p.bytes) { store.setStamp(p.name, null); continue }
            if (store.stamp(p.name) == stamp) continue
            store.setStamp(p.name, if (verifyFile(f, p.bytes, p.sha256)) stamp else null)
        }
        return filesReady()
    }

    private fun stampOf(f: File) = "${f.length()}:${f.lastModified()}"

    private val parts = listOf(
        Part(SigLipBundle.VISION_FILE, SigLipImageEmbedder.MODEL_BYTES, SigLipImageEmbedder.MODEL_SHA256),
        Part(SigLipBundle.TEXT_FILE, SigLipTextEmbedder.MODEL_BYTES, SigLipTextEmbedder.MODEL_SHA256),
        Part(SigLipBundle.TOKENIZER_FILE, SigLipBundle.TOKENIZER_BYTES, SigLipBundle.TOKENIZER_SHA256),
    )
}
