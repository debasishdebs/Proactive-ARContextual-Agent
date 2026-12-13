package com.rokid.context.work.frames.detect

import android.content.Context
import com.rokid.context.ai.detect.FaceEngine
import com.rokid.context.ai.detect.OcrEngine
import com.rokid.context.ai.detect.VehicleDetector
import com.rokid.context.ai.local.LocalModels
import com.rokid.context.data.models.LocalModelStore
import java.io.File

/**
 * The process-wide detector and OCR engine (one instance each, so the model budget's entry always names the live sessions). Files come from the model catalog: `yolox-tiny-vehicle` (one file) and `ppocr-v3-text`
 * (detector and recogniser); a file counts as present only with its catalog size. Nothing is created until the first call.
 */
object DetectionEngines {
    @Volatile private var vehicle: VehicleDetector? = null
    @Volatile private var ocr: OcrEngine? = null
    @Volatile private var face: FaceEngine? = null

    private fun file(context: Context, id: String, index: Int): File? {
        val m = LocalModels.byId(id) ?: return null
        val spec = (m.files.getOrNull(index)) ?: if (index == 0) com.rokid.context.ai.local.ModelFile(m.file, m.url, m.sha256, m.bytes) else return null
        return File(LocalModelStore.modelsDir(context), spec.file).takeIf { it.isFile && it.length() == spec.bytes }
    }

    fun vehicleReady(context: Context) = file(context, "yolox-tiny-vehicle", 0) != null
    fun faceReady(context: Context) = file(context, "face-yunet-sface", 0) != null
    /** Naming needs the recogniser as well (the count needs only the detector). */
    fun faceNamesReady(context: Context) = file(context, "face-yunet-sface", 0) != null && file(context, "face-yunet-sface", 1) != null
    fun ocrReady(context: Context) = file(context, "ppocr-v3-text", 0) != null && file(context, "ppocr-v3-text", 1) != null

    fun vehicle(context: Context): VehicleDetector = vehicle ?: synchronized(this) {
        vehicle ?: VehicleDetector(file(context, "yolox-tiny-vehicle", 0) ?: File(LocalModelStore.modelsDir(context), "yolox_tiny.onnx")).also { vehicle = it }
    }

    fun ocr(context: Context): OcrEngine = ocr ?: synchronized(this) {
        ocr ?: OcrEngine(file(context, "ppocr-v3-text", 0) ?: File(LocalModelStore.modelsDir(context), "ch_PP-OCRv3_det_infer.onnx"), file(context, "ppocr-v3-text", 1) ?: File(LocalModelStore.modelsDir(context), "ch_PP-OCRv3_rec_infer.onnx")).also { ocr = it }
    }

    fun face(context: Context): FaceEngine = face ?: synchronized(this) {
        val dir = LocalModelStore.modelsDir(context)
        face ?: FaceEngine(file(context, "face-yunet-sface", 0) ?: File(dir, "face_detection_yunet_2023mar.onnx"), file(context, "face-yunet-sface", 1) ?: File(dir, "face_recognition_sface_2021dec.onnx")).also { face = it }
    }
}
