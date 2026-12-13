package com.rokid.context.core.model

/**
 * Owner ruling 13 Dec 2026: the master switch "On-device models" (Settings) gates the GENERATIVE and VISION on-device models (the offline captioner, llama text generation, detectors, the classifier). The retrieval
 * embedders are not behind it. Lower-level interface so every loader module can ask without depending on the module that stores the switch. Checked on entry to protected native work, every call, not only a cold load.
 */
fun interface ModelGate { fun allowed(): Boolean }

/** The process-wide gate the app sets at start from its stored switch. Default: allowed (library users and tests). */
object ModelGates { @Volatile var onDevice: ModelGate = ModelGate { true } }
