package com.rokid.context.ai.local

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.rokid.context.ai.ProviderResponseException
import com.rokid.context.core.log.PcLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.LongBuffer
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** `last_hidden_state` of ONE unpadded text: [shape] as the model reported it, [data] row-major. */
class HiddenStates(val shape: LongArray, val data: FloatArray)

/** One inference session. Batch size is always 1: the quantised model's output depends on its batchmates, so texts are never batched or padded. */
interface NomicTextSession : AutoCloseable {
    fun run(ids: LongArray, mask: LongArray): HiddenStates
}

/**
 * Admission for the NATIVE calls of one caller, carried in its coroutine context (D7c C7): [OnnxTextEmbedder.raw] asks [allowed] inside its lock before every native call and throws [NativeCallAdmissionException]
 * when it says no. Callers that carry none (searches, ordinary indexing) are not affected. [allowed] must be cheap and never throw.
 */
class NativeCallAdmission(private val allowed: () -> Boolean) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<NativeCallAdmission>
    fun require() { if (!allowed()) throw NativeCallAdmissionException() }
}

/** The caller's [NativeCallAdmission] said no (the charger was unplugged or the phone got hot): nothing was run for this text. No message: fixed reason only. */
class NativeCallAdmissionException : Exception(null as String?)

/** The text engine cannot serve right now (session creation failed recently, or the embedder is closed). Retry after [retryInMs] ms (0 = never, closed). */
class OnnxTextUnavailableException(val retryInMs: Long) : RuntimeException("on-device text embedding unavailable")

/** Runs [task] once after [delayMs]; closing the handle cancels it. */
fun interface IdleScheduler {
    fun schedule(delayMs: Long, task: Runnable): AutoCloseable
}

/** One shared daemon thread for all idle timers. */
object DefaultIdleScheduler : IdleScheduler {
    private val pool by lazy {
        ScheduledThreadPoolExecutor(1) { r -> Thread(r, "onnx-text-idle").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
    }

    override fun schedule(delayMs: Long, task: Runnable): AutoCloseable {
        val f: ScheduledFuture<*> = pool.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return AutoCloseable { f.cancel(false) }
    }
}

/**
 * Nomic text v1.5 over ONNX Runtime: prefixed text in, the RAW mean-pooled 768 vector out (the NomicText layer-norm/256/L2 stays elsewhere).
 *
 *  - ONE text per `session.run`, no padding (the int8 model is dynamically quantised).
 *  - The session (about 480 CPU-ms to create) is created lazily, kept while in use, unloaded after [idleMs] without a call and on [trim]/[close]. The
 *    vocabulary is dropped with it.
 *  - Failure state is per embedder (= per file pair, rebuilt when the files change): after a failed create, retry only after 1, then 10, then 60
 *    minutes ([retryDelaysMs], the last repeats). Invalid files ([OnnxTextAssetsException]) do not open anything.
 *  - One inference at a time ([lock]); it is released between texts and cancellation is checked before each one. An ORT run itself cannot be interrupted.
 */
class OnnxTextEmbedder(
    private val modelFile: File,
    private val vocabFile: File,
    private val threads: Int = defaultThreads(),
    private val assets: OnnxTextAssets = OnnxTextAssets(),
    private val sessionFactory: (File, Int) -> NomicTextSession = { f, t -> OrtNomicTextSession(f.path, t) },
    private val tokenizerLoader: (File) -> NomicWordPiece = NomicWordPiece::load,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduler: IdleScheduler = DefaultIdleScheduler,
    private val idleMs: Long = IDLE_MS,
    private val retryDelaysMs: List<Long> = RETRY_DELAYS_MS,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : AutoCloseable {
    init { require(threads >= 1 && idleMs > 0 && retryDelaysMs.isNotEmpty()) { "config" } }

    private class Loaded(val session: NomicTextSession, val tokenizer: NomicWordPiece, val key: String)

    // All below is guarded by [lock] (idle handle and failure state included); [closed] and [trimWanted] are the only cross-thread signals.
    private val lock = Mutex()
    private var loaded: Loaded? = null
    private var idleHandle: AutoCloseable? = null
    private var lastUsedMs = 0L
    private var failures = 0
    private var retryAtMs = 0L
    private var failureKey: String? = null
    @Volatile private var closed = false
    @Volatile private var trimWanted = false
    @Volatile private var idleFired = false

    /** Raw pooled 768 vectors for already prefixed texts, in order. */
    suspend fun raw(inputs: List<String>): List<FloatArray> {
        val out = ArrayList<FloatArray>(inputs.size)
        for (text in inputs) {
            currentCoroutineContext().ensureActive()
            out += lock.withLock {
                // D7c C7: the caller's admission (migration work: charger and thermal) is asked INSIDE the lock, right before EACH native call: a text that waited for the lock while the phone was unplugged never runs.
                currentCoroutineContext()[NativeCallAdmission]?.require()
                withContext(dispatcher) { embedOne(text) }
            }
        }
        return out
    }

    /** Unloads the session now (immediately when idle, right after the running text otherwise). The embedder stays usable. */
    fun trim() {
        trimWanted = true
        if (lock.tryLock()) try { unloadLocked() } finally { lock.unlock() }
    }

    /** Unloads and refuses further calls. */
    override fun close() {
        closed = true
        trim()
    }

    /** Test/diagnostic: is a session currently held. */
    internal fun isLoaded(): Boolean = loaded != null

    private suspend fun embedOne(text: String): FloatArray {
        if (closed) throw OnnxTextUnavailableException(0)
        val l = ensureLoaded()
        currentCoroutineContext()[NativeCallAdmission]?.require() // round-2 P2: asked again right before inference: the first check precedes the dispatcher handoff and a cold session setup
        val ids = l.tokenizer.encode(text)
        val mask = LongArray(ids.size) { 1L }
        val hidden = try {
            l.session.run(ids, mask)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PcLog.w(TAG, "inference failed class=${e.javaClass.simpleName}")
            unloadLocked()
            recordFailure(l.key)
            throw ProviderResponseException("On-device text embedding failed")
        }
        val pooled = pool(hidden, mask, ids.size)
        lastUsedMs = clock()
        if (trimWanted) unloadLocked() else scheduleIdle(idleMs)
        return pooled
    }

    private suspend fun ensureLoaded(): Loaded {
        val current = loaded
        if (current != null && current.key == assets.currentKey(modelFile, vocabFile)) return current
        if (current != null) unloadLocked() // a file changed under us: never keep serving from the old session
        val verified = assets.verify(modelFile, vocabFile) // typed error when invalid; hashing is off-thread and cached
        if (failureKey != verified.key) { failureKey = verified.key; failures = 0; retryAtMs = 0L }
        val now = clock()
        if (failures > 0 && now < retryAtMs) throw OnnxTextUnavailableException(retryAtMs - now)
        var session: NomicTextSession? = null
        try {
            val tok = tokenizerLoader(vocabFile)
            session = sessionFactory(modelFile, threads)
            val l = Loaded(session, tok, verified.key)
            loaded = l
            failures = 0; retryAtMs = 0L
            trimWanted = false
            lastUsedMs = clock()
            scheduleIdle(idleMs)
            return l
        } catch (e: CancellationException) {
            runCatching { session?.close() }
            throw e
        } catch (e: Throwable) {
            runCatching { session?.close() }
            PcLog.w(TAG, "session create failed class=${e.javaClass.simpleName}")
            recordFailure(verified.key)
            throw OnnxTextUnavailableException(retryAtMs - clock())
        }
    }

    private fun recordFailure(key: String) {
        failureKey = key
        failures++
        retryAtMs = clock() + retryDelaysMs[minOf(failures - 1, retryDelaysMs.size - 1)]
    }

    private fun unloadLocked() {
        trimWanted = false
        runCatching { idleHandle?.close() }
        idleHandle = null
        val l = loaded
        loaded = null
        if (l != null) runCatching { l.session.close() }
    }

    private fun scheduleIdle(delayMs: Long) {
        if (idleHandle != null && !idleFired) return
        idleFired = false
        idleHandle = scheduler.schedule(delayMs) { onIdleTimer() }
    }

    private fun onIdleTimer() {
        if (!lock.tryLock()) { idleFired = true; return } // a text is running: it re-arms the timer when it ends (the handle is only touched under [lock])
        try {
            idleHandle = null
            if (loaded == null) return
            val remaining = idleMs - (clock() - lastUsedMs)
            if (remaining <= 0) { unloadLocked(); PcLog.i(TAG, "session unloaded idle") } else scheduleIdle(remaining)
        } finally { lock.unlock() }
    }

    companion object {
        const val DIMS = 768
        const val IDLE_MS = 10 * 60_000L
        val RETRY_DELAYS_MS = listOf(1 * 60_000L, 10 * 60_000L, 60 * 60_000L)
        private const val TAG = "OnnxTextEmbedder"

        /** Same policy as llama.cpp's `thread_count()`: min(4, cores/2), at least 1. */
        fun defaultThreads(cores: Int = Runtime.getRuntime().availableProcessors()): Int = (if (cores <= 0) 2 else cores / 2).coerceIn(1, 4)

        /** Validates `[1, L, 768]` with finite values and returns the mask-weighted mean over the L tokens. */
        internal fun pool(h: HiddenStates, mask: LongArray, seqLen: Int): FloatArray {
            if (h.shape.size != 3 || h.shape[0] != 1L || h.shape[1] != seqLen.toLong() || h.shape[2] != DIMS.toLong() || h.data.size != seqLen * DIMS || mask.size != seqLen)
                throw ProviderResponseException("On-device text embedding returned an unexpected shape")
            val sum = DoubleArray(DIMS)
            var count = 0.0
            for (t in 0 until seqLen) {
                if (mask[t] == 0L) continue
                count += 1.0
                val base = t * DIMS
                for (d in 0 until DIMS) sum[d] += h.data[base + d].toDouble()
            }
            if (count == 0.0) throw ProviderResponseException("On-device text embedding had an empty mask")
            return FloatArray(DIMS) { d ->
                val v = (sum[d] / count).toFloat()
                if (!v.isFinite()) throw ProviderResponseException("On-device text embedding returned non-finite values")
                v
            }
        }
    }
}

/** The real ONNX Runtime session: int64 `input_ids`, `attention_mask` [1,L] (+ zero `token_type_ids` when declared) in, `last_hidden_state` out. */
internal class OrtNomicTextSession(modelPath: String, threads: Int) : NomicTextSession {
    private val env = OrtEnvironment.getEnvironment()
    private val ort: OrtSession
    private val wantsTypeIds: Boolean

    init {
        val opts = OrtSession.SessionOptions()
        try {
            opts.setIntraOpNumThreads(threads)
            opts.setInterOpNumThreads(1)
            opts.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            ort = env.createSession(modelPath, opts)
        } finally { opts.close() }
        val missing = listOf("input_ids", "attention_mask").filter { it !in ort.inputNames } + listOf("last_hidden_state").filter { it !in ort.outputNames }
        if (missing.isNotEmpty()) { ort.close(); throw IllegalArgumentException("model lacks ${missing.size} required tensors") }
        wantsTypeIds = "token_type_ids" in ort.inputNames
    }

    override fun run(ids: LongArray, mask: LongArray): HiddenStates {
        require(ids.isNotEmpty() && ids.size == mask.size) { "ids/mask" }
        val shape = longArrayOf(1, ids.size.toLong())
        val tensors = ArrayList<OnnxTensor>(3)
        try {
            val feed = HashMap<String, OnnxTensor>()
            fun put(name: String, v: LongArray) { val t = OnnxTensor.createTensor(env, LongBuffer.wrap(v), shape); tensors += t; feed[name] = t }
            put("input_ids", ids)
            put("attention_mask", mask)
            if (wantsTypeIds) put("token_type_ids", LongArray(ids.size))
            ort.run(feed, setOf("last_hidden_state")).use { r ->
                val t = r.get("last_hidden_state").get() as OnnxTensor
                val fb = t.floatBuffer
                val data = FloatArray(fb.remaining())
                fb.get(data)
                return HiddenStates(t.info.shape, data)
            }
        } finally { tensors.forEach { runCatching { it.close() } } }
    }

    override fun close() = ort.close()
}
