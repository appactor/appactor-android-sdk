package com.appactor.screens

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacementRuleEngineTest {
    private val rowA = "00000000-0000-7000-8000-000000000101"
    private val revA = "00000000-0000-7000-8000-000000000201"
    private val buildA = "00000000-0000-7000-8000-000000000301"
    private val rowB = "00000000-0000-7000-8000-000000000102"
    private val revB = "00000000-0000-7000-8000-000000000202"
    private val buildB = "00000000-0000-7000-8000-000000000302"

    private fun entry(rowId: String = rowA, revId: String = revA, buildId: String = buildA): ScreenCatalogEntry =
        ScreenCatalogEntry(
            screenRowId = rowId,
            buildId = buildId,
            revisionId = revId,
            revisionNumber = 1,
            schemaVersion = "1",
            compilerVersion = "1.3.0",
            compilerDigest = "c".repeat(64),
            minSdkVersion = "0.0.1",
            capabilities = listOf("motion@1"),
            sourceLanguage = "en-US",
            languages = listOf("en-US"),
            cdnNamespace = ScreenTestFixtures.CDN_NAMESPACE,
            artifacts = emptyMap(),
            assetIds = emptyList(),
            screenRefs = emptyList(),
            publishContentHash = "d".repeat(64),
        )

    private fun variant(
        id: String = "v1",
        screenId: String = "paywall_a",
        rowId: String = rowA,
        revId: String = revA,
        buildId: String = buildA,
        weightBp: Int = 10_000,
        position: Int = 0,
    ): PublicScreenManifestVariant = PublicScreenManifestVariant(
        id = id,
        name = "Variant $id",
        screenId = screenId,
        screenRowId = rowId,
        revisionId = revId,
        buildId = buildId,
        weightBp = weightBp,
        position = position,
    )

    private fun campaign(
        id: String,
        priority: Int = 100,
        targetExperimentId: String? = null,
        variants: List<PublicScreenManifestVariant> = listOf(variant()),
        startsAt: String? = null,
        endsAt: String? = null,
        targetingRules: JsonObject = JsonObject(emptyMap()),
        frequencyCap: ScreenFrequencyCap? = null,
    ): PublicScreenManifestCampaign = PublicScreenManifestCampaign(
        id = id,
        name = "Campaign $id",
        priority = priority,
        targetScreenId = variants.firstOrNull()?.screenRowId,
        targetExperimentId = targetExperimentId,
        salt = "salt-$id",
        splitVersion = 1,
        variants = variants,
        startsAt = startsAt,
        endsAt = endsAt,
        targetingRules = targetingRules,
        frequencyCap = frequencyCap,
    )

    private val baseEntries = mapOf(
        "paywall_a" to entry(rowA, revA, buildA),
        "paywall_b" to entry(rowB, revB, buildB),
    )

    private val baseNow = 1_760_000_000.0

    @Test
    fun `sorts by priority asc then UTF-16 id asc and marks subsequent campaigns lower_priority_than_match`() {
        val result = PlacementRuleEngine.evaluate(
            campaigns = listOf(
                campaign(id = "c_b", priority = 10),
                campaign(id = "c_Z", priority = 10),
                campaign(id = "c_a", priority = 5),
                campaign(id = "c_c", priority = 20),
            ),
            entries = baseEntries,
            blockedRevisionIds = emptySet(),
            context = PlacementEvaluationContext(nowEpochSeconds = baseNow),
        )

        assertEquals("c_a", result.matched?.id)
        assertEquals(PlacementDecisionReason.MATCHED, result.decisionReason)
        assertEquals(
            listOf("c_a", "c_Z", "c_b", "c_c"),
            result.evaluatedCampaigns.map { it.campaignId },
        )
        assertEquals(
            listOf(
                CampaignEvaluationReason.MATCHED,
                CampaignEvaluationReason.LOWER_PRIORITY_THAN_MATCH,
                CampaignEvaluationReason.LOWER_PRIORITY_THAN_MATCH,
                CampaignEvaluationReason.LOWER_PRIORITY_THAN_MATCH,
            ),
            result.evaluatedCampaigns.map { it.reason },
        )
    }

    @Test
    fun `skips legacy experiment campaigns, empty variants, zero-weight variants, blocked revisions, and catalog mismatches`() {
        val result = PlacementRuleEngine.evaluate(
            campaigns = listOf(
                campaign(id = "1_exp", priority = 1, targetExperimentId = "exp-legacy"),
                campaign(id = "2_empty", priority = 2, variants = emptyList()),
                campaign(id = "3_zero", priority = 3, variants = listOf(variant(weightBp = 0))),
                campaign(
                    id = "4_blocked_over_missing",
                    priority = 4,
                    variants = listOf(
                        variant(id = "va", screenId = "missing_slug", rowId = rowA, revId = revA, buildId = buildA, weightBp = 5_000, position = 0),
                        variant(id = "vb", screenId = "paywall_b", rowId = rowB, revId = revB.uppercase(), buildId = buildB, weightBp = 5_000, position = 1),
                    ),
                ),
                campaign(
                    id = "5_missing_entry",
                    priority = 5,
                    variants = listOf(variant(screenId = "paywall_missing", rowId = rowA, revId = revA, buildId = buildA)),
                ),
                campaign(
                    id = "6_mismatched_build",
                    priority = 6,
                    variants = listOf(variant(screenId = "paywall_a", rowId = rowA, revId = revA, buildId = buildB)),
                ),
                campaign(id = "7_ok", priority = 7),
            ),
            entries = baseEntries,
            blockedRevisionIds = setOf(revB),
            context = PlacementEvaluationContext(nowEpochSeconds = baseNow),
        )

        assertEquals("7_ok", result.matched?.id)
        assertEquals(
            listOf(
                "1_exp" to CampaignEvaluationReason.MISSING_TARGET,
                "2_empty" to CampaignEvaluationReason.MISSING_TARGET,
                "3_zero" to CampaignEvaluationReason.MISSING_TARGET,
                "4_blocked_over_missing" to CampaignEvaluationReason.BLOCKED_REVISION,
                "5_missing_entry" to CampaignEvaluationReason.NOT_ACTIVE_IN_CATALOG,
                "6_mismatched_build" to CampaignEvaluationReason.NOT_ACTIVE_IN_CATALOG,
                "7_ok" to CampaignEvaluationReason.MATCHED,
            ),
            result.evaluatedCampaigns.map { it.campaignId to it.reason },
        )
    }

    @Test
    fun `enforces half-open time window including timezone offsets and fails closed on malformed timestamps`() {
        val windowCampaign = campaign(
            id = "win",
            startsAt = "2026-10-10T12:00:00+02:00", // 10:00:00Z
            endsAt = "2026-10-10T10:00:10Z",
        )
        val startUtc = java.time.Instant.parse("2026-10-10T10:00:00Z").epochSecond.toDouble()

        val before = PlacementRuleEngine.evaluate(
            listOf(windowCampaign),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = startUtc - 1.0),
        )
        assertEquals(CampaignEvaluationReason.BEFORE_START, before.evaluatedCampaigns.single().reason)

        val atStart = PlacementRuleEngine.evaluate(
            listOf(windowCampaign),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = startUtc),
        )
        assertEquals("win", atStart.matched?.id)

        val atEnd = PlacementRuleEngine.evaluate(
            listOf(windowCampaign),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = startUtc + 10.0),
        )
        assertEquals(CampaignEvaluationReason.AFTER_END, atEnd.evaluatedCampaigns.single().reason)

        val malformed = PlacementRuleEngine.evaluate(
            listOf(campaign(id = "bad_start", startsAt = "not-a-date")),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = startUtc),
        )
        assertEquals(CampaignEvaluationReason.BEFORE_START, malformed.evaluatedCampaigns.single().reason)
    }

    @Test
    fun `enforces country, platform, compareVersions with pre-release stripping, and invalid version fail-closed`() {
        assertEquals(0, PlacementRuleEngine.compareVersions("2.1.0-beta.3", "2.1.0"))
        assertEquals(0, PlacementRuleEngine.compareVersions("v2.1.0-beta.3", "2.1.0"))
        assertEquals(0, PlacementRuleEngine.compareVersions("1.2", "1.2.0"))
        assertEquals(1, PlacementRuleEngine.compareVersions("1.10.0", "1.2.9"))
        assertEquals(-1, PlacementRuleEngine.compareVersions("1.2.0", "1.2.1"))

        val rules = buildJsonObject {
            put("countries", buildJsonArray { add(JsonPrimitive("tr")); add(JsonPrimitive("US")) })
            put("platforms", buildJsonArray { add(JsonPrimitive("android")) })
            put("appVersionMin", "1.2.0")
            put("appVersionMax", "2.1.0")
        }
        val c = campaign(id = "geo_ver", targetingRules = rules)

        val missingCountry = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = null, appVersion = "1.5.0"),
        )
        assertEquals(CampaignEvaluationReason.COUNTRY_MISMATCH, missingCountry.evaluatedCampaigns.single().reason)

        val wrongPlatform = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = " tr ", appVersion = "1.5.0", platform = "ios"),
        )
        assertEquals(CampaignEvaluationReason.PLATFORM_MISMATCH, wrongPlatform.evaluatedCampaigns.single().reason)

        val invalidVersion = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = "tr", appVersion = "beta-only"),
        )
        assertEquals(CampaignEvaluationReason.VERSION_BELOW_MIN, invalidVersion.evaluatedCampaigns.single().reason)

        val inclusivePrereleaseMax = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = " us ", appVersion = "v2.1.0-beta.3"),
        )
        assertEquals("geo_ver", inclusivePrereleaseMax.matched?.id)

        val inclusiveShortMin = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = "TR", appVersion = "1.2"),
        )
        assertEquals("geo_ver", inclusiveShortMin.matched?.id)

        val aboveMax = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(nowEpochSeconds = baseNow, country = "TR", appVersion = "2.1.1"),
        )
        assertEquals(CampaignEvaluationReason.VERSION_ABOVE_MAX, aboveMax.evaluatedCampaigns.single().reason)
    }

    @Test
    fun `requires all entitlements and strict typed attributes without coercion`() {
        val rules = buildJsonObject {
            put("entitlements", buildJsonArray { add(JsonPrimitive("pro")); add(JsonPrimitive("beta")) })
            put(
                "attributes",
                buildJsonObject {
                    put("isTrial", true)
                    put("tier", "gold")
                    put("streak", 1)
                },
            )
        }
        val c = campaign(id = "ent_attr", targetingRules = rules)

        val missingEnt = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                entitlements = setOf("pro"),
                attributes = mapOf(
                    "isTrial" to JsonPrimitive(true),
                    "tier" to JsonPrimitive("gold"),
                    "streak" to JsonPrimitive(1),
                ),
            ),
        )
        assertEquals(CampaignEvaluationReason.MISSING_ENTITLEMENT, missingEnt.evaluatedCampaigns.single().reason)

        val coercedBoolInt = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                entitlements = setOf("pro", "beta"),
                attributes = mapOf(
                    "isTrial" to JsonPrimitive(1),
                    "tier" to JsonPrimitive("gold"),
                    "streak" to JsonPrimitive(1),
                ),
            ),
        )
        assertEquals(CampaignEvaluationReason.ATTRIBUTE_MISMATCH, coercedBoolInt.evaluatedCampaigns.single().reason)

        val coercedBoolString = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                entitlements = setOf("pro", "beta"),
                attributes = mapOf(
                    "isTrial" to JsonPrimitive("true"),
                    "tier" to JsonPrimitive("gold"),
                    "streak" to JsonPrimitive(1),
                ),
            ),
        )
        assertEquals(CampaignEvaluationReason.ATTRIBUTE_MISMATCH, coercedBoolString.evaluatedCampaigns.single().reason)

        val coercedNumString = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                entitlements = setOf("pro", "beta"),
                attributes = mapOf(
                    "isTrial" to JsonPrimitive(true),
                    "tier" to JsonPrimitive("gold"),
                    "streak" to JsonPrimitive("1"),
                ),
            ),
        )
        assertEquals(CampaignEvaluationReason.ATTRIBUTE_MISMATCH, coercedNumString.evaluatedCampaigns.single().reason)

        val exactMatch = PlacementRuleEngine.evaluate(
            listOf(c),
            baseEntries,
            emptySet(),
            PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                entitlements = setOf("pro", "beta", "extra"),
                attributes = mapOf(
                    "isTrial" to JsonPrimitive(true),
                    "tier" to JsonPrimitive("gold"),
                    "streak" to JsonPrimitive(1.0),
                ),
            ),
        )
        assertEquals("ent_attr", exactMatch.matched?.id)
    }

    @Test
    fun `frequency cap rejects capped campaign and continues to next eligible campaign`() {
        val result = PlacementRuleEngine.evaluate(
            campaigns = listOf(
                campaign(id = "c_non_positive", priority = 1, frequencyCap = ScreenFrequencyCap(maxImpressions = 0, windowSeconds = 3600)),
                campaign(id = "c_capped", priority = 2, frequencyCap = ScreenFrequencyCap(maxImpressions = 2, windowSeconds = 3600)),
                campaign(id = "c_fallback", priority = 3, frequencyCap = ScreenFrequencyCap(maxImpressions = 2, windowSeconds = 3600)),
            ),
            entries = baseEntries,
            blockedRevisionIds = emptySet(),
            context = PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                campaignImpressions = mapOf("c_capped" to 2, "c_fallback" to 1),
            ),
        )

        assertEquals("c_fallback", result.matched?.id)
        assertEquals(
            listOf(
                CampaignEvaluationReason.FREQUENCY_CAP_REACHED,
                CampaignEvaluationReason.FREQUENCY_CAP_REACHED,
                CampaignEvaluationReason.MATCHED,
            ),
            result.evaluatedCampaigns.map { it.reason },
        )

        val allCapped = PlacementRuleEngine.evaluate(
            campaigns = listOf(
                campaign(id = "c_only", priority = 1, frequencyCap = ScreenFrequencyCap(maxImpressions = 1, windowSeconds = 60)),
            ),
            entries = baseEntries,
            blockedRevisionIds = emptySet(),
            context = PlacementEvaluationContext(
                nowEpochSeconds = baseNow,
                campaignImpressions = mapOf("c_only" to 1),
            ),
        )
        assertNull(allCapped.matched)
        assertEquals(FallbackEligibility.FREQUENCY_CAP_REACHED, allCapped.fallbackEligibility())
        assertTrue(allCapped.evaluatedCampaigns.single().reason == CampaignEvaluationReason.FREQUENCY_CAP_REACHED)
    }
}
