package com.rokid.context.ai.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelsTest {
    @Test fun catalogEntriesArePinnedAndWellFormed() {
        val pinned = Regex("^https://[^/]+/.+/resolve/[0-9a-f]{40}/.+$")
        for (m in LocalModels.all) {
            assertTrue(m.id, m.url.startsWith("https://"))
            assertTrue(m.id, pinned.matches(m.url))
            assertTrue(m.id, Regex("^[0-9a-f]{64}$").matches(m.sha256))
            assertTrue(m.id, m.bytes > 0)
            assertTrue(m.id, m.files.size > 1 || m.url.endsWith("/" + m.file))
            assertEquals(m, LocalModels.byId(m.id))
        }
        assertEquals(LocalModels.all.size, LocalModels.all.map { it.id }.toSet().size)
        assertNull(LocalModels.byId("nope"))
        for (f in LocalModels.all.flatMap { it.files }) {
            assertTrue(f.file, Regex("^https://[^/]+/.+/resolve/[0-9a-f]{40}/.+$").matches(f.url))
            assertTrue(f.file, Regex("^[0-9a-f]{64}$").matches(f.sha256))
        }
    }

    @Test fun nomicPinnedToCommitAndSha() {
        val m = LocalModels.byId("nomic-embed-v1.5")!!
        assertEquals("Apache-2.0", m.license)
        assertEquals("Recommended", m.note)
        assertEquals(768, m.dims)
        val text = m.files[0]
        assertEquals("https://huggingface.co/nomic-ai/nomic-embed-text-v1.5-GGUF/resolve/0188c9bf409793f810680a5a431e7b899c46104c/nomic-embed-text-v1.5.Q8_0.gguf", text.url)
        assertEquals("3e24342164b3d94991ba9692fdc0dd08e3fd7362e0aacc396a9a5c54a544c3b7", text.sha256)
        assertEquals(146_146_432L, text.bytes)
        val vision = m.files[1]
        assertEquals("https://huggingface.co/nomic-ai/nomic-embed-vision-v1.5/resolve/e3a725bce72db07ca4adb1d83da08903f3ee02f8/onnx/model_quantized.onnx", vision.url)
        assertEquals("ba9107df6e412828dae8c675096209aa39f6536de8ec8d9a872665b54dc750c3", vision.sha256)
        assertEquals(96_745_606L, vision.bytes)
    }

    @Test fun bundleHasTextAndVisionFiles() {
        val m = LocalModels.byId("nomic-embed-v1.5")!!
        assertEquals(2, m.files.size)
        assertTrue(m.files.any { it.file.endsWith(".gguf") })
        assertTrue(m.files.any { it.file.endsWith(".onnx") })
        assertEquals(m.file, m.files.first().file) // the primary file is the text GGUF
        assertEquals(m.files.sumOf { it.bytes }, m.totalBytes)
        assertEquals(2, m.files.map { it.file }.toSet().size)
    }

    @Test fun bgeSmallStaysListedUnchanged() {
        val m = LocalModels.byId("bge-small-en-v1.5-q8")!!
        assertEquals(1, m.files.size)
        assertEquals("bge-small-en-v1.5-q8", m.id)
        assertEquals("bge-small (English)", m.title)
        assertEquals("bge-small-en-v1.5-q8_0.gguf", m.file)
        assertEquals(
            "https://huggingface.co/CompendiumLabs/bge-small-en-v1.5-gguf/resolve/d32f8c040ea3b516330eeb75b72bcc2d3a780ab7/bge-small-en-v1.5-q8_0.gguf",
            m.url,
        )
        assertEquals(36_806_944L, m.bytes)
        assertEquals("ec38e8da142596baa913124ae50550de284b6916bf59577ef2f0cb9660c2f514", m.sha256)
        assertEquals("English", m.languages)
        assertEquals(384, m.dims)
        assertEquals(90, m.ramEstimateMb)
        assertTrue(m.license.startsWith("MIT"))
        assertNull(m.note)
    }

    @Test fun siglip2IsListedOptInWithSizeAndNeverTheDefault() {
        val m = LocalModels.byId("siglip2-base-p16-224")!!
        assertEquals(false, m.bindable)
        assertEquals(listOf("siglip2-base-p16-224.vision_model_quantized.onnx", "siglip2-base-p16-224.text_model_quantized.onnx", "siglip2-base-p16-224.tokenizer.model"), m.files.map { it.file })
        assertEquals(m.file, m.files.first().file)
        assertEquals(94_553_333L + 283_438_275L + 4_241_003L, m.totalBytes)
        assertEquals("the estimate is the larger tower (text, about 620 MB); the budget never loads the two together", 620, m.ramEstimateMb)
        assertEquals("tokenizer sha in the catalog is the one the photo-search model checks", m.files[2].sha256, com.rokid.context.ai.embed.siglip.SigLipBundle.TOKENIZER_SHA256)
        assertEquals("5f2b401c1a4fc095702a5d45348e17ad46c4f87064085365b43c6e8eaa5c0070", m.files[0].sha256)
        assertEquals("3a0603d3a00c05a80a6ded4743c16aaac7b1e62cdcc7e362e7ce418659b96400", m.files[1].sha256)
        assertEquals("61a7b147390c64585d6c3543dd6fc636906c9af3865a5548f27f31aee1d4c8e2", m.files[2].sha256)
        assertEquals("Apache-2.0", m.license)
        // Listed after the existing entries, which keep their order; the others stay bindable and Nomic stays the only "Recommended".
        assertEquals(listOf("bge-small-en-v1.5-q8", "nomic-embed-v1.5", "nomic-embed-text-onnx-v1.5", "siglip2-base-p16-224", "smolvlm2-500m-q8", "yolox-tiny-vehicle", "ppocr-v3-text", "face-yunet-sface"), LocalModels.all.map { it.id })
        assertEquals(listOf("nomic-embed-v1.5"), LocalModels.all.filter { it.note == "Recommended" }.map { it.id })
        assertTrue(LocalModels.all.filter { !it.id.startsWith("siglip2") && !it.id.startsWith("smolvlm2") && !it.id.startsWith("yolox") && !it.id.startsWith("ppocr") && !it.id.startsWith("face-") && !it.id.startsWith("nomic-embed-text-onnx") }.all { it.bindable })
    }

    @Test fun yoloxTinyIsASingleFileApache2DetectorThatIsNeverBound() {
        val m = LocalModels.byId("yolox-tiny-vehicle")!!
        assertEquals(false, m.bindable); assertEquals("Apache-2.0", m.license)
        assertEquals("yolox_tiny.onnx", m.file); assertEquals(20_219_662L, m.totalBytes)
        assertEquals("427cc366d34e27ff7a03e2899b5e3671425c262ea2291f88bb942bc1cc70b0f7", m.sha256)
        assertTrue(m.url.startsWith("https://huggingface.co/hr16/yolox-onnx/resolve/a124b32c3b7c5cebda1c7cd96178f0f9d2050125/") && m.url.endsWith("/" + m.file))
        assertEquals(150, m.ramEstimateMb)
    }

    @Test fun ppocrIsATwoFileApache2BundleThatIsNeverBound() {
        val m = LocalModels.byId("ppocr-v3-text")!!
        assertEquals(false, m.bindable); assertEquals("Apache-2.0", m.license)
        assertEquals(listOf("ch_PP-OCRv3_det_infer.onnx", "ch_PP-OCRv3_rec_infer.onnx"), m.files.map { it.file })
        assertEquals(listOf(2_432_880L, 10_690_752L), m.files.map { it.bytes })
        assertEquals(listOf("3439588c030faea393a54515f51e983d8e155b19a2e8aba7891934c1cf0de526", "897a3ededb38fee0dae2c1ccee38241f37df202c9509e3abca02e9217c5ee615"), m.files.map { it.sha256 })
        for (f in m.files) assertTrue(f.url, f.url.startsWith("https://huggingface.co/SWHL/RapidOCR/resolve/1cfba2e90fc938db55889873735088de210cc173/PP-OCRv3/"))
    }

    @Test fun faceBundleIsTwoPinnedFilesAndNeverBound() {
        val m = LocalModels.byId("face-yunet-sface")!!
        assertEquals(false, m.bindable)
        assertEquals(listOf("face_detection_yunet_2023mar.onnx", "face_recognition_sface_2021dec.onnx"), m.files.map { it.file })
        assertEquals(listOf(232_589L, 38_696_353L), m.files.map { it.bytes })
        assertEquals(listOf("8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4", "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79"), m.files.map { it.sha256 })
    }

    @Test fun smolvlm2IsATwoFileApache2BundleThatIsNeverBound() {
        val m = LocalModels.byId("smolvlm2-500m-q8")!!
        assertEquals(false, m.bindable)
        assertEquals("Apache-2.0", m.license)
        assertEquals(listOf("SmolVLM2-500M-Video-Instruct-Q8_0.gguf", "mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf"), m.files.map { it.file })
        assertEquals(m.file, m.files.first().file)
        assertEquals(listOf(436_808_704L, 108_785_184L), m.files.map { it.bytes })
        assertEquals(545_593_888L, m.totalBytes)
        assertEquals("6f67b8036b2469fcd71728702720c6b51aebd759b78137a8120733b4d66438bc", m.files[0].sha256)
        assertEquals("921dc7e259f308e5b027111fa185efcbf33db13f6e35749ddf7f5cdb60ef520b", m.files[1].sha256)
        for (f in m.files) {
            assertTrue(f.url, f.url.startsWith("https://huggingface.co/ggml-org/SmolVLM2-500M-Video-Instruct-GGUF/resolve/ccd7aae53bcb1997355c2f094959e72b3642ce17/"))
            assertTrue(f.url.endsWith("/" + f.file))
        }
        assertEquals(listOf("nomic-embed-v1.5"), LocalModels.all.filter { it.note == "Recommended" }.map { it.id })
    }

    @Test fun theOnnxTextEngineIsASeparateNonBindableEntryPinnedToTheAssetConstants() {
        val m = LocalModels.byId("nomic-embed-text-onnx-v1.5")!!
        assertEquals(false, m.bindable)
        assertEquals(setOf(OnnxTextAssets.MODEL_FILE, OnnxTextAssets.VOCAB_FILE), m.files.map { it.file }.toSet())
        val model = m.files.single { it.file == OnnxTextAssets.MODEL_FILE }; val vocab = m.files.single { it.file == OnnxTextAssets.VOCAB_FILE }
        assertEquals(OnnxTextAssets.MODEL_BYTES, model.bytes); assertEquals(OnnxTextAssets.MODEL_SHA256, model.sha256)
        assertEquals(OnnxTextAssets.VOCAB_BYTES, vocab.bytes); assertEquals(OnnxTextAssets.VOCAB_SHA256, vocab.sha256)
        assertTrue(m.files.all { "e9b6763023c676ca8431644204f50c2b100d9aab" in it.url })
        // the legacy bundle (GGUF anchor + vision) is untouched: still exactly its two files and still bindable
        val legacy = LocalModels.byId("nomic-embed-v1.5")!!
        assertEquals(listOf("nomic-embed-text-v1.5.Q8_0.gguf", "nomic-embed-vision-v1.5.model_quantized.onnx"), legacy.files.map { it.file })
        assertTrue(legacy.bindable)
    }
}
