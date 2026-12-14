package com.rokid.context.prompt

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rokid.context.ai.contract.PromptKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SeedAssetsTest {
    @get:org.junit.Rule val pcLogShadow = com.rokid.context.ai.PcLogToShadowRule()
    @Test fun everySeedUsesOnlyKnownVariablesAndHasTheRequiredOnes() {
        val seeds = AssetPromptSeeds(ApplicationProvider.getApplicationContext())
        PromptKey.entries.forEach { k ->
            val t = seeds.template(k)
            assertNotEquals("$k fell back to the built-in seed", BuiltInPromptSeeds.template(k), t)
            assertEquals("$k unknown", emptyList<String>(), TemplateVariables.unknown(t))
            assertEquals("$k missing", emptySet<String>(), TemplateVariables.missing(k, t))
        }
        PromptKey.entries.forEach { k ->
            assertEquals("$k built-in", emptySet<String>(), TemplateVariables.missing(k, BuiltInPromptSeeds.template(k)))
        }
    }

    @Test fun missingAssetFallsBackAndLogsOnlyTheClassAndKey() {
        ShadowLog.clear()
        val seeds = AssetPromptSeeds(ApplicationProvider.getApplicationContext(), dir = "prompts/absent")
        assertEquals(BuiltInPromptSeeds.template(PromptKey.NUDGE), seeds.template(PromptKey.NUDGE))
        val logs = ShadowLog.getLogsForTag("AssetPromptSeeds")
        assertEquals(1, logs.size)
        assertEquals("Seed asset missing for NUDGE; using the built-in seed", logs[0].msg)
        assertEquals(null, logs[0].throwable)
    }

    /**
     * The shipped ANSWER default (asset seed + default schema) is pinned. When it changes, add this fingerprint to
     * PromptDefaults.PREVIOUS so installs still on it are upgraded, then update it here.
     */
    @Test fun shippedAnswerDefaultIsPinnedAndThePreviousOneUpgrades() {
        val seeds = AssetPromptSeeds(ApplicationProvider.getApplicationContext())
        val current = PromptDefaults.fingerprint(seeds.template(PromptKey.ANSWER).trim(), com.rokid.context.ai.contract.DefaultSchemas.text(PromptKey.ANSWER))
        assertEquals("e71a3d773fc4af22a5eb64b56939a9245153a75f814834f445eded5af61e8d8d", current)
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.ANSWER).contains("4235a1301a8aad35e73715eef4331716edc854d90159cf64d2a7f0365b40e7a4"))
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.ANSWER).contains("ee96b07885414eccb3067b4f1623df27a5a6d00725a6bea33797d2c5dc8c1dc1")) // the v1.0 seed (no {{now}}, no window note) upgrades
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.ANSWER).contains("81a974f69c5ab1cdbfa03c93cc5157b08c5c18d00a8d20c8c922bbcef0e4d2a4")) // the unqualified last-state seed upgrades
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.ANSWER).contains("81620ec484aeb107fa2e34545a120c45de339d391626a2fc65c6a2da2da2a7f6")) // the seed before the evidence-card and identity rules upgrades
        assertEquals(false, PromptDefaults.PREVIOUS.getValue(PromptKey.ANSWER).contains(current))
    }

    /** v1.17: the strict identity rule is in the default Ask template. */
    @Test fun answerSeedCarriesTheStrictIdentityRuleAndTheCardNote() {
        val t = AssetPromptSeeds(ApplicationProvider.getApplicationContext()).template(PromptKey.ANSWER)
        assertEquals(true, t.contains("An unnamed person described in a caption") && t.contains("is NOT assumed to be a named or related person") && t.contains("unconfirmed, or refuse, unless a card names them"))
        assertEquals(true, t.contains("evidence card"))
        assertEquals(emptySet<String>(), TemplateVariables.missing(PromptKey.ANSWER, t))
    }

    /** Retrieval quality (spec section 6): the ANSWER seed knows today's date, the window note and the last-seen-state rule, and keeps the data and privacy rules. */
    @Test fun answerSeedCarriesNowTheWindowNoteAndTheLastSeenRule() {
        val t = AssetPromptSeeds(ApplicationProvider.getApplicationContext()).template(PromptKey.ANSWER)
        assertEquals(true, t.contains("Now: {{now}}"))
        assertEquals(true, t.contains("note line says which time window"))
        assertEquals(true, t.contains("3a)") && t.contains("latest state only among the retrieved memories") && t.contains("may be incomplete") && !t.contains("last state you saw"))
        assertEquals(true, t.contains("3b)") && t.contains("from other dates"))
        assertEquals(true, t.contains("Only when nothing relevant was retrieved"))
        assertEquals(emptySet<String>(), TemplateVariables.missing(PromptKey.ANSWER, t))
    }

    /** The VISION_EXTRACT default with the provenance contract is pinned; the pre-provenance one (seed + FACTS schema) upgrades. */
    @Test fun shippedVisionDefaultIsPinnedAndThePreProvenanceOneUpgrades() {
        val seeds = AssetPromptSeeds(ApplicationProvider.getApplicationContext())
        val current = PromptDefaults.fingerprint(seeds.template(PromptKey.VISION_EXTRACT).trim(), com.rokid.context.ai.contract.DefaultSchemas.text(PromptKey.VISION_EXTRACT))
        assertEquals("61e9802bf57e464756b998889ac7890411aef04e4da1aa20ed34a98f01681bd9", current)
        // The old hash is recomputed from a committed copy of the OLD seed + OLD facts schema text, not re-asserted as a constant.
        fun res(name: String) = checkNotNull(javaClass.classLoader!!.getResourceAsStream("prompts_old/$name")).bufferedReader().readText()
        val old = PromptDefaults.fingerprint(res("vision_extract_seed.txt").trim(), res("vision_extract_facts_schema.json").trimEnd('\n'))
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.VISION_EXTRACT).contains(old))
        assertEquals(false, old == current)
        // The seed before the sign-text rule (v2): recomputed from its committed copy, and still upgraded.
        val v2 = PromptDefaults.fingerprint(res("vision_extract_seed_v2.txt").trim(), com.rokid.context.ai.contract.DefaultSchemas.text(PromptKey.VISION_EXTRACT))
        assertEquals("df262c3711776a9a2a48b6f7b5a433ebceb4b0328b7879533a7b75bac1d4d8da", v2)
        assertEquals(true, PromptDefaults.PREVIOUS.getValue(PromptKey.VISION_EXTRACT).contains(v2))
        assertEquals(false, v2 == current)
        val seed = seeds.template(PromptKey.VISION_EXTRACT)
        assertEquals(true, seed.contains("double quotes") && seed.contains("Copy no other text"))
        assertEquals(false, PromptDefaults.PREVIOUS.getValue(PromptKey.VISION_EXTRACT).contains(current))
    }
}
