package com.rokid.context.capture.plan

import com.rokid.context.core.model.BatterySaver
import com.rokid.context.core.model.SaverLevel
import kotlin.test.Test
import kotlin.test.assertEquals

/** A level's rest cut-offs must survive the fusion store's own validation (an inverted pair would drop BOTH, silently). */
class BatterySaverFusionTest {
    @Test fun everyLevelsCutoffsSurviveClean() {
        for (l in SaverLevel.entries.filter { it != SaverLevel.OFF }) {
            val v = BatterySaver.glasses(l)
            val want = mapOf("stillFrac" to v.restStillFrac!!, "stillFracWithImage" to v.restStillFracWithImage!!).filterValues { true }
            val kept = FusionSettings.clean(want)
            // clean keeps only non-default keys: the pair either survives or equals its default
            for ((k, x) in want) assertEquals(x, kept[k] ?: FusionSettings.DEFAULTS.getValue(k), "$l $k")
        }
    }
}
