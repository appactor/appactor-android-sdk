package com.appactor.screens

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigInteger
import java.time.OffsetDateTime
import java.util.Locale

/**
 * Pure, zero-I/O placement campaign rule and catalog eligibility engine.
 */
internal object PlacementRuleEngine {
    private val leadingVersionRegex = Regex("^v?(\\d+(?:\\.\\d+)*)", RegexOption.IGNORE_CASE)

    internal fun evaluate(
        campaigns: List<PublicScreenManifestCampaign>,
        entries: Map<String, ScreenCatalogEntry>,
        blockedRevisionIds: Set<String>,
        context: PlacementEvaluationContext,
    ): PlacementEvaluationResult {
        if (campaigns.isEmpty()) {
            return PlacementEvaluationResult(
                matched = null,
                decisionReason = PlacementDecisionReason.NO_CAMPAIGNS,
                evaluatedCampaigns = emptyList(),
            )
        }

        // Tie-break by UTF-16 code-unit order on campaign id.
        val sorted = campaigns.sortedWith(compareBy<PublicScreenManifestCampaign>({ it.priority }, { it.id }))
        val blockedLower = blockedRevisionIds.mapTo(HashSet(blockedRevisionIds.size)) { it.lowercase(Locale.ROOT) }
        val normalizedCountry = context.country?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val normalizedPlatform = context.platform.trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
        val appVersionSegments = context.appVersion?.let(::parseVersionSegments)

        var matched: PublicScreenManifestCampaign? = null
        val evaluated = ArrayList<EvaluatedCampaign>(sorted.size)

        for (campaign in sorted) {
            if (matched != null) {
                evaluated.add(
                    EvaluatedCampaign(
                        campaignId = campaign.id,
                        name = campaign.name,
                        priority = campaign.priority,
                        matched = false,
                        reason = CampaignEvaluationReason.LOWER_PRIORITY_THAN_MATCH,
                    ),
                )
                continue
            }

            val rejection = evaluateCampaignEligibility(
                campaign = campaign,
                entries = entries,
                blockedLower = blockedLower,
                context = context,
                normalizedCountry = normalizedCountry,
                normalizedPlatform = normalizedPlatform,
                appVersionSegments = appVersionSegments,
            )

            if (rejection == null) {
                matched = campaign
                evaluated.add(
                    EvaluatedCampaign(
                        campaignId = campaign.id,
                        name = campaign.name,
                        priority = campaign.priority,
                        matched = true,
                        reason = CampaignEvaluationReason.MATCHED,
                    ),
                )
            } else {
                evaluated.add(
                    EvaluatedCampaign(
                        campaignId = campaign.id,
                        name = campaign.name,
                        priority = campaign.priority,
                        matched = false,
                        reason = rejection,
                    ),
                )
            }
        }

        return PlacementEvaluationResult(
            matched = matched,
            decisionReason = if (matched != null) {
                PlacementDecisionReason.MATCHED
            } else {
                PlacementDecisionReason.NO_MATCHING_CAMPAIGN
            },
            evaluatedCampaigns = evaluated,
        )
    }

    /**
     * Compares leading numeric version segments (e.g. `v2.1.0-beta.3 == 2.1.0`, `1.2 == 1.2.0`),
     * padding missing trailing segments with `0`.
     */
    internal fun compareVersions(a: String, b: String): Int {
        val pa = parseVersionSegments(a) ?: emptyList()
        val pb = parseVersionSegments(b) ?: emptyList()
        return compareSegments(pa, pb)
    }

    internal fun parseVersionSegments(raw: String): List<BigInteger>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val match = leadingVersionRegex.find(trimmed) ?: return null
        val parts = match.groupValues[1].split('.')
        val segments = ArrayList<BigInteger>(parts.size)
        for (part in parts) {
            segments.add(part.toBigIntegerOrNull() ?: return null)
        }
        return segments
    }

    private fun compareSegments(a: List<BigInteger>, b: List<BigInteger>): Int {
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val na = if (i < a.size) a[i] else BigInteger.ZERO
            val nb = if (i < b.size) b[i] else BigInteger.ZERO
            val cmp = na.compareTo(nb)
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun evaluateCampaignEligibility(
        campaign: PublicScreenManifestCampaign,
        entries: Map<String, ScreenCatalogEntry>,
        blockedLower: Set<String>,
        context: PlacementEvaluationContext,
        normalizedCountry: String?,
        normalizedPlatform: String?,
        appVersionSegments: List<BigInteger>?,
    ): CampaignEvaluationReason? {
        if (campaign.targetExperimentId != null) return CampaignEvaluationReason.MISSING_TARGET
        if (campaign.variants.isEmpty()) return CampaignEvaluationReason.MISSING_TARGET

        val weightedVariants = campaign.variants.filter { it.weightBp > 0 }
        if (weightedVariants.isEmpty()) return CampaignEvaluationReason.MISSING_TARGET

        // Check every weighted variant for revocation before reporting missing or mismatched catalog entries.
        var hasMissingOrMismatched = false
        for (variant in weightedVariants) {
            if (variant.revisionId.lowercase(Locale.ROOT) in blockedLower) {
                return CampaignEvaluationReason.BLOCKED_REVISION
            }
            val entry = entries[variant.screenId]
            if (entry != null && entry.revisionId.lowercase(Locale.ROOT) in blockedLower) {
                return CampaignEvaluationReason.BLOCKED_REVISION
            }
            if (entry == null ||
                !entry.screenRowId.equals(variant.screenRowId, ignoreCase = true) ||
                !entry.revisionId.equals(variant.revisionId, ignoreCase = true) ||
                !entry.buildId.equals(variant.buildId, ignoreCase = true)
            ) {
                hasMissingOrMismatched = true
            }
        }
        if (hasMissingOrMismatched) return CampaignEvaluationReason.NOT_ACTIVE_IN_CATALOG

        if (campaign.startsAt != null) {
            val startsAtSec = parseIsoEpochSeconds(campaign.startsAt)
                ?: return CampaignEvaluationReason.BEFORE_START
            if (context.nowEpochSeconds < startsAtSec) {
                return CampaignEvaluationReason.BEFORE_START
            }
        }
        if (campaign.endsAt != null) {
            val endsAtSec = parseIsoEpochSeconds(campaign.endsAt)
                ?: return CampaignEvaluationReason.AFTER_END
            if (context.nowEpochSeconds >= endsAtSec) {
                return CampaignEvaluationReason.AFTER_END
            }
        }

        evaluateTargetingRules(
            rules = campaign.targetingRules,
            context = context,
            normalizedCountry = normalizedCountry,
            normalizedPlatform = normalizedPlatform,
            appVersionSegments = appVersionSegments,
        )?.let { return it }

        val cap = campaign.frequencyCap
        if (cap != null) {
            if (cap.maxImpressions <= 0 || cap.windowSeconds <= 0) {
                return CampaignEvaluationReason.FREQUENCY_CAP_REACHED
            }
            val impressions = context.campaignImpressions[campaign.id] ?: 0
            if (impressions >= cap.maxImpressions) {
                return CampaignEvaluationReason.FREQUENCY_CAP_REACHED
            }
        }

        return null
    }

    private fun evaluateTargetingRules(
        rules: JsonObject,
        context: PlacementEvaluationContext,
        normalizedCountry: String?,
        normalizedPlatform: String?,
        appVersionSegments: List<BigInteger>?,
    ): CampaignEvaluationReason? {
        rules["countries"]?.takeIf { it !is JsonNull }?.let { raw ->
            val list = raw as? JsonArray ?: return CampaignEvaluationReason.COUNTRY_MISMATCH
            if (list.isNotEmpty()) {
                if (normalizedCountry == null) return CampaignEvaluationReason.COUNTRY_MISMATCH
                val matched = list.any { element ->
                    val entry = element as? JsonPrimitive
                    entry != null &&
                        entry.isString &&
                        entry.content.trim().uppercase(Locale.ROOT) == normalizedCountry
                }
                if (!matched) return CampaignEvaluationReason.COUNTRY_MISMATCH
            }
        }

        rules["platforms"]?.takeIf { it !is JsonNull }?.let { raw ->
            val list = raw as? JsonArray ?: return CampaignEvaluationReason.PLATFORM_MISMATCH
            if (list.isNotEmpty()) {
                if (normalizedPlatform == null) return CampaignEvaluationReason.PLATFORM_MISMATCH
                val matched = list.any { element ->
                    val entry = element as? JsonPrimitive
                    entry != null &&
                        entry.isString &&
                        entry.content.trim().lowercase(Locale.ROOT) == normalizedPlatform
                }
                if (!matched) return CampaignEvaluationReason.PLATFORM_MISMATCH
            }
        }

        rules["appVersionMin"]?.takeIf { it !is JsonNull }?.let { raw ->
            val boundPrimitive = raw as? JsonPrimitive
            val minSegments = if (boundPrimitive != null && boundPrimitive.isString) {
                parseVersionSegments(boundPrimitive.content)
            } else {
                null
            }
            if (appVersionSegments == null ||
                minSegments == null ||
                compareSegments(appVersionSegments, minSegments) < 0
            ) {
                return CampaignEvaluationReason.VERSION_BELOW_MIN
            }
        }

        rules["appVersionMax"]?.takeIf { it !is JsonNull }?.let { raw ->
            val boundPrimitive = raw as? JsonPrimitive
            val maxSegments = if (boundPrimitive != null && boundPrimitive.isString) {
                parseVersionSegments(boundPrimitive.content)
            } else {
                null
            }
            if (appVersionSegments == null ||
                maxSegments == null ||
                compareSegments(appVersionSegments, maxSegments) > 0
            ) {
                return CampaignEvaluationReason.VERSION_ABOVE_MAX
            }
        }

        rules["entitlements"]?.takeIf { it !is JsonNull }?.let { raw ->
            val list = raw as? JsonArray ?: return CampaignEvaluationReason.MISSING_ENTITLEMENT
            if (list.isNotEmpty()) {
                for (element in list) {
                    val req = element as? JsonPrimitive
                    if (req == null || !req.isString || req.content !in context.entitlements) {
                        return CampaignEvaluationReason.MISSING_ENTITLEMENT
                    }
                }
            }
        }

        rules["attributes"]?.takeIf { it !is JsonNull }?.let { raw ->
            val required = raw as? JsonObject ?: return CampaignEvaluationReason.ATTRIBUTE_MISMATCH
            if (required.isNotEmpty()) {
                for ((key, expectedElement) in required.entries) {
                    val actual = context.attributes[key] ?: return CampaignEvaluationReason.ATTRIBUTE_MISMATCH
                    val expected = expectedElement as? JsonPrimitive
                        ?: return CampaignEvaluationReason.ATTRIBUTE_MISMATCH
                    if (!strictAttributeEquals(actual, expected)) {
                        return CampaignEvaluationReason.ATTRIBUTE_MISMATCH
                    }
                }
            }
        }

        return null
    }

    /**
     * Strict JSON primitive equality without coercing between string, boolean, and number.
     */
    internal fun strictAttributeEquals(actual: JsonPrimitive, expected: JsonPrimitive): Boolean {
        if (actual is JsonNull || expected is JsonNull) return false
        if (actual.isString || expected.isString) {
            return actual.isString && expected.isString && actual.content == expected.content
        }
        val actualBool = actual.booleanOrNull
        val expectedBool = expected.booleanOrNull
        if (actualBool != null || expectedBool != null) {
            return actualBool != null && expectedBool != null && actualBool == expectedBool
        }
        val actualLong = parseStrictLong(actual.content)
        val expectedLong = parseStrictLong(expected.content)
        if (actualLong != null && expectedLong != null) {
            return actualLong == expectedLong
        }
        val actualDouble = actual.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return false
        val expectedDouble = expected.content.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return false
        return actualDouble == expectedDouble
    }

    private fun parseStrictLong(content: String): Long? {
        if (content.contains('.') || content.contains('e', ignoreCase = true)) return null
        return content.toLongOrNull()
    }

    private fun parseIsoEpochSeconds(raw: String): Double? =
        runCatching {
            val instant = OffsetDateTime.parse(raw.trim()).toInstant()
            instant.epochSecond.toDouble() + instant.nano / 1_000_000_000.0
        }.getOrNull()
}
