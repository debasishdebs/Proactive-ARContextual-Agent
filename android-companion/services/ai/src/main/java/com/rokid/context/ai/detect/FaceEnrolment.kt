package com.rokid.context.ai.detect

/**
 * Turns a name and 1 to 8 reference photos into an [EnrolledPerson] (v1.4.1). Per photo the largest face of at least [FaceThresholds.MIN_FACE_WIDTH_PX] is aligned and embedded: one template per usable photo. Refusals are a typed
 * [Status], never an exception; the caller saves the person into the [FaceVault]. Names, photos and templates are never logged. The detector and recogniser are injected (production: [FaceEngine]).
 */
class FaceEnrolment(
    /** Faces of a photo WITH embeddings (production: `FaceEngine.faces(rgb, w, h, withEmbeddings = true)`). */
    private val faces: suspend (rgb: ByteArray, w: Int, h: Int) -> List<FaceResult>,
    /** The template of a whole image that is already a face crop (production: `FaceEngine.embedWhole`). */
    private val embedWhole: suspend (rgb: ByteArray, w: Int, h: Int) -> FloatArray,
    private val decode: (ByteArray) -> FaceImage? = FaceImages::decode,
    private val thumbnail: (FaceImage, FaceBox?) -> ByteArray? = FaceImages::thumbnail,
    private val newId: () -> String = { java.util.UUID.randomUUID().toString() },
) {
    enum class Status { OK, NAME_INVALID, TOO_MANY_PHOTOS, NO_FACE, FACE_TOO_SMALL, MODELS_UNAVAILABLE }

    /** [person] is set only for [Status.OK]; [used] photos gave a template, [skipped] did not (no face, too small, unreadable). */
    class Result(val status: Status, val person: EnrolledPerson? = null, val used: Int = 0, val skipped: Int = 0)

    /** Reference photos of the person: each needs a detected face at least 40 px wide. No photo with a usable face is [Status.NO_FACE] (or [Status.FACE_TOO_SMALL] when faces were found but all narrower than that). */
    suspend fun enrol(name: String, photos: List<ByteArray>): Result = run(name, photos, crops = false)

    /** For pictures that are already tight face crops: when the detector misses (or finds only a tiny face) the whole image is treated as the face. */
    suspend fun enrolFromCrops(name: String, photos: List<ByteArray>): Result = run(name, photos, crops = true)

    private suspend fun run(rawName: String, photos: List<ByteArray>, crops: Boolean): Result {
        val name = rawName.trim()
        if (!validName(name)) return Result(Status.NAME_INVALID)
        if (photos.size > MAX_PHOTOS) return Result(Status.TOO_MANY_PHOTOS)
        val templates = ArrayList<FloatArray>(); var thumb: ByteArray? = null; var small = 0
        try {
            for (jpeg in photos) {
                val img = decode(jpeg) ?: continue
                val found = faces(img.rgb, img.w, img.h).filter { it.embedding != null }
                val best = found.maxByOrNull { it.box.w * it.box.h }
                val template: FloatArray; val box: FaceBox?
                when {
                    best != null && (crops || best.box.w >= FaceThresholds.MIN_FACE_WIDTH_PX) -> { template = best.embedding!!; box = best.box }
                    crops -> { template = embedWhole(img.rgb, img.w, img.h); box = null }
                    else -> { if (best != null) small++; continue }
                }
                templates += template
                if (thumb == null) thumb = thumbnail(img, box)
            }
        } catch (e: DetectionRefused) { return Result(Status.MODELS_UNAVAILABLE) }
        if (templates.isEmpty()) return Result(if (small > 0) Status.FACE_TOO_SMALL else Status.NO_FACE, skipped = photos.size)
        return Result(Status.OK, EnrolledPerson(newId(), name, templates, thumb), used = templates.size, skipped = photos.size - templates.size)
    }

    companion object {
        const val MAX_PHOTOS = 8
        /** Templates one person keeps (the vault refuses more): reference photos can be added until this many. */
        const val MAX_TEMPLATES = 16
        /** "Not them" faces one person keeps (v1.26): the newest are kept when more come. */
        const val MAX_NEGATIVES = 32
        const val MAX_NAME = 40
        /** A name is 1 to 40 characters with at least one letter or digit (the search token is made from it). */
        fun validName(name: String): Boolean = name.isNotBlank() && name.length <= MAX_NAME && DetectionTags.slug(name).isNotEmpty()
    }
}
