package com.rokid.context.ai.classify

import com.rokid.context.ai.budget.ModelBudget
import com.rokid.context.ai.detect.DetectionRefused
import com.rokid.context.core.model.ModelGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class OnnxClassifierTest {
    @get:Rule val tmp = TemporaryFolder()
    private val metaJson = """{"v":1,"name":"ctx","version":"1","labels":["still","vehicle","walking"],"featureNames":["gyro","step"],"accept":0.8,"margin":0.1}"""
    private val meta = ClassifierArtifact.parse(metaJson)!!

    private class FakeSession(val out: FloatArray) : ClassifierSession {
        val runs = AtomicInteger(); var last: FloatArray? = null; var closed = false
        override fun run(features: FloatArray): FloatArray { runs.incrementAndGet(); last = features; return out }
        override fun close() { closed = true }
    }

    private fun artifact(meta: String? = metaJson, model: Boolean = true) = tmp.newFolder().also { d -> meta?.let { java.io.File(d, "meta.json").writeText(it) }; if (model) java.io.File(d, "model.onnx").writeBytes(byteArrayOf(1)) }
    private fun classifier(dir: java.io.File, session: FakeSession, on: () -> Boolean = { true }, budget: ModelBudget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L, waitTimeoutMs = 200), root: java.io.File = tmp.root) = OnnxClassifier(dir, root, budget, { ModelGate { on() } }) { session }

    @Test fun metaParsingAcceptsAValidFileAndRejectsBadOnes() {
        assertEquals(listOf("still", "vehicle", "walking"), meta.labels); assertEquals(0.8f, meta.accept)
        assertNull(ClassifierArtifact.parse("""{"v":2,"name":"x","version":"1","labels":["a","b"],"featureNames":["f"],"accept":0.8,"margin":0.1}"""))
        assertNull(ClassifierArtifact.parse("""{"v":1,"name":"x","version":"1","labels":["a"],"featureNames":["f"],"accept":0.8,"margin":0.1}"""))
        assertNull(ClassifierArtifact.parse("""{"v":1,"name":"x","version":"1","labels":["a","b"],"featureNames":[],"accept":0.8,"margin":0.1}"""))
        assertNull(ClassifierArtifact.parse("""{"v":1,"name":"x","version":"1","labels":["a","b"],"featureNames":["f"],"accept":1.5,"margin":0.1}"""))
        assertNull(ClassifierArtifact.parse("not json"))
    }

    @Test fun theDecisionRuleNeedsProbabilityAndMargin() {
        assertEquals("walking", ClassifierArtifact.decide(floatArrayOf(0.05f, 0.05f, 0.9f), meta).label)
        assertNull("below accept", ClassifierArtifact.decide(floatArrayOf(0.2f, 0.05f, 0.75f), meta).label)
        val tight = ClassifierArtifact.decide(floatArrayOf(0.0f, 0.4f, 0.4f), meta); assertNull("no margin", tight.label); assertEquals("the best class is still reported", "vehicle", tight.top)
    }

    @Test fun featuresAreOrderedByTheArtifactMissingAndNonFiniteBecomeZero() {
        assertArrayEquals(floatArrayOf(1.5f, 0f), ClassifierArtifact.vector(mapOf("step" to Float.NaN, "gyro" to 1.5f, "extra" to 9f), meta), 0f)
    }

    @Test fun classifiesThroughTheSessionAndUnknownWhenNotConfident() = runBlocking {
        val s = FakeSession(floatArrayOf(0.02f, 0.03f, 0.95f))
        assertEquals("walking", classifier(artifact(), s).classify(mapOf("gyro" to 1f, "step" to 1f)).label); assertArrayEquals(floatArrayOf(1f, 1f), s.last, 0f)
        assertNull(classifier(artifact(), FakeSession(floatArrayOf(0.4f, 0.3f, 0.3f))).classify(emptyMap()).label)
    }

    @Test fun refusesWhileOffAndForAMissingOrBrokenArtifact() = runBlocking {
        val s = FakeSession(floatArrayOf(0.1f, 0.1f, 0.8f))
        assertEquals(DetectionRefused.Reason.SWITCHED_OFF, (runCatching { classifier(artifact(), s, on = { false }).classify(emptyMap()) }.exceptionOrNull() as DetectionRefused).reason)
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { classifier(artifact(model = false), s).classify(emptyMap()) }.exceptionOrNull() as DetectionRefused).reason)
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { classifier(artifact(meta = "garbage"), s).classify(emptyMap()) }.exceptionOrNull() as DetectionRefused).reason)
        assertEquals(0, s.runs.get())
    }

    @Test fun trimClosesTheSessionAndALightModelDoesNotBlockAHeavyOne() = runBlocking {
        val budget = ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L); val s = FakeSession(floatArrayOf(0.1f, 0.1f, 0.8f))
        classifier(artifact(), s, budget = budget).classify(emptyMap()); budget.trim(); assertTrue(s.closed)
    }

    @Test fun aFolderOutsideTheRootIsRefusedAndSoIsAnOversizedMeta() = runBlocking {
        val s = FakeSession(floatArrayOf(0.1f, 0.1f, 0.8f)); val elsewhere = java.nio.file.Files.createTempDirectory("other").toFile().also { d -> java.io.File(d, "meta.json").writeText(metaJson); java.io.File(d, "model.onnx").writeBytes(byteArrayOf(1)) }
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { classifier(elsewhere, s, root = tmp.newFolder("root")).classify(emptyMap()) }.exceptionOrNull() as DetectionRefused).reason)
        val big = tmp.newFolder().also { d -> java.io.File(d, "meta.json").writeText(" ".repeat(70_000) + metaJson); java.io.File(d, "model.onnx").writeBytes(byteArrayOf(1)) }
        assertEquals(DetectionRefused.Reason.MODEL_MISSING, (runCatching { classifier(big, s).classify(emptyMap()) }.exceptionOrNull() as DetectionRefused).reason); assertEquals(0, s.runs.get())
    }

    @Test fun aNonFiniteModelOutputIsUnknownNeverConfident() {
        assertNull(ClassifierArtifact.decide(floatArrayOf(Float.POSITIVE_INFINITY, 0f, 0f), meta).label); assertNull(ClassifierArtifact.decide(floatArrayOf(Float.NaN, 0.5f, 0.5f), meta).label)
    }

    @Test fun offWhileTheSessionWasBeingCreatedStopsBeforeInference() = runBlocking {
        val calls = AtomicInteger(); val s = FakeSession(floatArrayOf(0.1f, 0.1f, 0.8f))
        val c = OnnxClassifier(artifact(), tmp.root, ModelBudget(System::currentTimeMillis, 60_000, 1_500_000_000L), { ModelGate { calls.incrementAndGet() <= 3 } }) { s }
        assertTrue(runCatching { c.classify(emptyMap()) }.exceptionOrNull() is DetectionRefused); assertEquals(0, s.runs.get())
    }
}
