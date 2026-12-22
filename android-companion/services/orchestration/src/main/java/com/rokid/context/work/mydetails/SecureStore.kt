package com.rokid.context.work.mydetails

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Named byte entries kept encrypted at rest ("My details": the owner's vehicles, people, devices, places, numbers). A missing, corrupt or tampered entry reads as null and never throws;
 * only [put] can fail, with an [IOException] (the caller then knows nothing was stored).
 */
interface SecureStore {
    suspend fun put(name: String, bytes: ByteArray)
    suspend fun get(name: String): ByteArray?
    /** Removes the entry. Throws [IOException] when it exists and could not be removed (the caller then knows it is still on disk and keeps its retry marker). */
    suspend fun delete(name: String)
    suspend fun names(prefix: String = ""): List<String>
    suspend fun wipe()

    /** Like [get] but says WHY there is nothing: [StoreRead.Absent] (no such entry), [StoreRead.Corrupt] (the entry failed authentication or is malformed: its content is gone for good) or [StoreRead.Unreadable] (a failure that may pass, such as a Keystore error). The default cannot tell the last two from absence. */
    /**
     * One pass over the entries starting with [prefix], each header classified once: the readable [ListResult.names], how many failed TRANSIENTLY (the Keystore or the disk: they may read later, and their name is unknown, so they
     * count for every prefix) and how many are CORRUPT (failed authentication or malformed: definitely no data; their name is unknown, so they never count against a prefix). [names] cannot tell these apart.
     */
    suspend fun listChecked(prefix: String): ListResult = ListResult(names(prefix), 0, 0)

    suspend fun getChecked(name: String): StoreRead = get(name)?.let { StoreRead.Data(it) } ?: StoreRead.Absent
}

class ListResult(val names: List<String>, val transientFailures: Int, val corruptCount: Int)

sealed class StoreRead {
    class Data(val bytes: ByteArray) : StoreRead()
    object Absent : StoreRead()
    object Corrupt : StoreRead()
    object Unreadable : StoreRead()
}

/** The AES key behind a [SecureStore]. Production: an Android Keystore key that cannot be exported; tests: an in-memory key (Robolectric has no real Keystore). */
interface KeyProvider {
    fun key(): SecretKey
    /** The key if it exists, WITHOUT creating one (null when it does not). The default cannot tell. */
    fun existingKey(): SecretKey? = key()
}

/** Reads with the existing key only: a missing key fails the read (which classifies as unreadable, never as corrupt) instead of being replaced by a new one. For screens that only look. */
class ReadOnlyKeys(private val inner: KeyProvider) : KeyProvider {
    override fun key(): SecretKey = inner.existingKey() ?: throw IOException("no key")
}

object AndroidKeystoreKeys : KeyProvider {
    const val ALIAS = "my_details_v1"
    private const val PROVIDER = "AndroidKeyStore"

    @Synchronized override fun existingKey(): SecretKey? = (KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(ALIAS, null) as? SecretKey)

    @Synchronized override fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }
}

/** A fixed AES key held in memory: for tests (and nothing else). */
class InMemoryKeys(private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) : KeyProvider { override fun key(): SecretKey = key }

/**
 * AES-256-GCM files under `filesDir/my_details/`. One file per entry; the file name is a hash of the entry name, so names are not visible on disk. A file holds the entry name sealed on its own (so [names] reads
 * only a small header, never a photo) and the bytes sealed with the name as additional data (an entry cannot be swapped for another's). The IV is made fresh by the cipher for every seal. Writes go to a temp file
 * that is renamed over the entry. The folder is excluded from backup and device transfer (BackupRulesTest) and removed by Delete all.
 */
class KeystoreSecureStore(context: Context, private val keys: KeyProvider = AndroidKeystoreKeys) : SecureStore {
    private val dir = File(context.applicationContext.filesDir, DIR)

    override suspend fun put(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                require(name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) { "bad entry name" }
                dir.mkdirs()
                val target = File(dir, fileName(name)); val tmp = File(dir, "${target.name}$TMP")
                try {
                    tmp.writeBytes(seal(name, bytes))
                    if (!tmp.renameTo(target)) throw IOException("rename failed")
                } finally { if (tmp.exists()) tmp.delete() }
            } catch (e: IOException) { throw e } catch (e: Exception) { throw IOException("not stored", e) }
        }
    }

    override suspend fun get(name: String): ByteArray? = withContext(Dispatchers.IO) { lock.withLock { read(File(dir, fileName(name)), name) } }

    override suspend fun getChecked(name: String): StoreRead = withContext(Dispatchers.IO) { lock.withLock { readChecked(File(dir, fileName(name)), name) } }

    override suspend fun listChecked(prefix: String): ListResult = withContext(Dispatchers.IO) {
        lock.withLock {
            val names = ArrayList<String>(); var transient = 0; var corrupt = 0
            for (f in listFilesOrThrow()) {
                try {
                    val name = headerOrThrow(f)
                    if (fileName(name) != f.name) corrupt++ else if (name.startsWith(prefix)) names += name
                } catch (_: javax.crypto.AEADBadTagException) { corrupt++ } catch (_: java.io.EOFException) { corrupt++ } catch (_: FormatException) { corrupt++ } catch (_: Exception) { transient++ }
            }
            ListResult(names.sorted(), transient, corrupt)
        }
    }

    /** The entry files. A folder that does not exist has none; a folder that exists but cannot be listed (an I/O error: [File.listFiles] returns null) is a FAILURE, never an empty listing. */
    private fun listFilesOrThrow(): Array<File> {
        if (!dir.exists()) return emptyArray()
        return dir.listFiles { f -> f.isFile && !f.name.endsWith(TMP) } ?: throw IOException("cannot list")
    }

    override suspend fun delete(name: String) = withContext(Dispatchers.IO) { lock.withLock { val f = File(dir, fileName(name)); if (f.exists() && !f.delete() && f.exists()) throw IOException("not deleted"); Unit } }

    override suspend fun names(prefix: String): List<String> = withContext(Dispatchers.IO) {
        lock.withLock {
            val files = listFilesOrThrow()
            files.mapNotNull { f -> header(f)?.takeIf { fileName(it) == f.name && it.startsWith(prefix) } }.sorted()
        }
    }

    override suspend fun wipe() = withContext(Dispatchers.IO) { lock.withLock { dir.deleteRecursively(); Unit } }

    private fun fileName(name: String): String = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Seals [plain] with additional data [aad]: the cipher picks the 12-byte IV (the Keystore insists on it). Returns IV and ciphertext. */
    private fun encrypt(plain: ByteArray, aad: ByteArray): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, keys.key()); updateAAD(aad) }
        check(c.iv.size == IV_BYTES) { "unexpected IV size" }
        return c.iv to c.doFinal(plain)
    }

    private fun decrypt(iv: ByteArray, sealed: ByteArray, aad: ByteArray): ByteArray =
        Cipher.getInstance(TRANSFORM).apply { init(Cipher.DECRYPT_MODE, keys.key(), GCMParameterSpec(TAG_BITS, iv)); updateAAD(aad) }.doFinal(sealed)

    private fun seal(name: String, bytes: ByteArray): ByteArray {
        val nm = name.toByteArray(Charsets.UTF_8)
        val (ivH, h) = encrypt(nm, HEADER_AAD); val (ivB, b) = encrypt(bytes, nm)
        return ByteArrayOutputStream().also { o -> DataOutputStream(o).apply { writeByte(VERSION); write(ivH); writeShort(h.size); write(h); write(ivB); write(b) } }.toByteArray()
    }

    /** The sealed entry name of [f], or null when the file is not a readable entry. */
    private fun header(f: File): String? = try {
        DataInputStream(f.inputStream().buffered()).use { i ->
            if (i.readUnsignedByte() != VERSION) return null
            val iv = ByteArray(IV_BYTES).also { i.readFully(it) }
            val len = i.readUnsignedShort(); if (len > MAX_NAME_BYTES + TAG_BITS / 8) return null
            String(decrypt(iv, ByteArray(len).also { i.readFully(it) }, HEADER_AAD), Charsets.UTF_8)
        }
    } catch (_: Exception) { null }

    private class FormatException : Exception()

    /** The sealed entry name of [f]; throws [FormatException] for a file that is not an entry and lets every other failure through for [listChecked] to classify. */
    private fun headerOrThrow(f: File): String = DataInputStream(f.inputStream().buffered()).use { i ->
        if (i.readUnsignedByte() != VERSION) throw FormatException()
        val iv = ByteArray(IV_BYTES).also { i.readFully(it) }
        val len = i.readUnsignedShort(); if (len > MAX_NAME_BYTES + TAG_BITS / 8 || len < TAG_BITS / 8) throw FormatException()   // shorter than a GCM tag: damaged (the Keystore would call it a generic block-size error)
        String(decrypt(iv, ByteArray(len).also { i.readFully(it) }, HEADER_AAD), Charsets.UTF_8)
    }

    private fun read(f: File, name: String): ByteArray? = try {
        if (!f.isFile) null else DataInputStream(f.inputStream().buffered()).use { i ->
            if (i.readUnsignedByte() != VERSION) return null
            val ivH = ByteArray(IV_BYTES).also { i.readFully(it) }
            val h = ByteArray(i.readUnsignedShort()).also { i.readFully(it) }
            val nm = name.toByteArray(Charsets.UTF_8)
            if (!decrypt(ivH, h, HEADER_AAD).contentEquals(nm)) return null
            val ivB = ByteArray(IV_BYTES).also { i.readFully(it) }
            decrypt(ivB, i.readBytes(), nm)
        }
    } catch (_: Exception) { null }

    /** A clear authentication failure or a malformed file is [StoreRead.Corrupt]; any other failure (the Keystore, the disk) may be transient and is [StoreRead.Unreadable]. */
    private fun readChecked(f: File, name: String): StoreRead {
        if (!f.isFile) return StoreRead.Absent
        return try {
            DataInputStream(f.inputStream().buffered()).use { i ->
                if (i.readUnsignedByte() != VERSION) return StoreRead.Corrupt
                val ivH = ByteArray(IV_BYTES).also { i.readFully(it) }
                val h = ByteArray(i.readUnsignedShort()).also { i.readFully(it) }
                if (h.size < TAG_BITS / 8) return StoreRead.Corrupt
                val nm = name.toByteArray(Charsets.UTF_8)
                if (!decrypt(ivH, h, HEADER_AAD).contentEquals(nm)) return StoreRead.Corrupt
                val ivB = ByteArray(IV_BYTES).also { i.readFully(it) }
                val body = i.readBytes(); if (body.size < TAG_BITS / 8) return StoreRead.Corrupt
                StoreRead.Data(decrypt(ivB, body, nm))
            }
        } catch (_: javax.crypto.AEADBadTagException) { StoreRead.Corrupt } catch (_: java.io.EOFException) { StoreRead.Corrupt } catch (_: Exception) { StoreRead.Unreadable }
    }

    companion object {
        /** `files/my_details`: pinned in BackupRulesTest and removed by Delete all. */
        const val DIR = "my_details"
        private const val TMP = ".tmp"
        private const val VERSION = 1
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val MAX_NAME_BYTES = 400
        private const val TRANSFORM = "AES/GCM/NoPadding"
        private val HEADER_AAD = "my-details-name".toByteArray()
        /** One folder per process: every instance shares it, so one lock serialises them. */
        private val lock = Mutex()
    }
}

/** For other code's tests: the same contract without files or a key. */
class InMemorySecureStore : SecureStore {
    private val map = java.util.TreeMap<String, ByteArray>()
    /** Test hook: after this many more successful puts every [put] throws, as a full disk would (null = never). */
    @Volatile var putsBeforeFailure: Int? = null
    override suspend fun put(name: String, bytes: ByteArray) {
        synchronized(map) { putsBeforeFailure?.let { if (it <= 0) throw IOException("disk full"); putsBeforeFailure = it - 1 }; map[name] = bytes.copyOf() }
    }
    override suspend fun get(name: String): ByteArray? = synchronized(map) { map[name]?.copyOf() }
    /** Test hook: while true every [delete] of an existing entry throws and keeps it, as a locked file would. */
    @Volatile var failDeletes = false
    override suspend fun delete(name: String) { synchronized(map) { if (failDeletes && name in map) throw IOException("not deleted"); map.remove(name) } }
    override suspend fun names(prefix: String): List<String> = synchronized(map) { map.keys.filter { it.startsWith(prefix) } }
    override suspend fun wipe() { synchronized(map) { map.clear() } }
}
