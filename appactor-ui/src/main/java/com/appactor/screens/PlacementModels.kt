package com.appactor.screens

import com.appactor.android.spi.AppActorScreensScreenContext
import com.appactor.android.spi.InternalAppActorScreensApi
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure local inputs for evaluating a placement's campaigns without network calls.
 */
internal data class PlacementEvaluationContext(
    internal val nowEpochSeconds: Double,
    internal val country: String? = null,
    internal val appVersion: String? = null,
    internal val platform: String = "android",
    internal val entitlements: Set<String> = emptySet(),
    internal val attributes: Map<String, JsonPrimitive> = emptyMap(),
    internal val campaignImpressions: Map<String, Int> = emptyMap(),
)

/**
 * Rejection and match reasons produced during placement campaign evaluation.
 */
internal enum class CampaignEvaluationReason(internal val wireValue: String) {
    MATCHED("matched"),
    BEFORE_START("before_start"),
    AFTER_END("after_end"),
    COUNTRY_MISMATCH("country_mismatch"),
    PLATFORM_MISMATCH("platform_mismatch"),
    VERSION_BELOW_MIN("version_below_min"),
    VERSION_ABOVE_MAX("version_above_max"),
    MISSING_ENTITLEMENT("missing_entitlement"),
    ATTRIBUTE_MISMATCH("attribute_mismatch"),
    FREQUENCY_CAP_REACHED("frequency_cap_reached"),
    LOWER_PRIORITY_THAN_MATCH("lower_priority_than_match"),
    MISSING_TARGET("missing_target"),
    BLOCKED_REVISION("blocked_revision"),
    NOT_ACTIVE_IN_CATALOG("not_active_in_catalog"),
}

internal data class EvaluatedCampaign(
    internal val campaignId: String,
    internal val name: String,
    internal val priority: Int,
    internal val matched: Boolean,
    internal val reason: CampaignEvaluationReason,
)

internal enum class PlacementDecisionReason(internal val wireValue: String) {
    MATCHED("matched"),
    NO_CAMPAIGNS("no_campaigns"),
    NO_MATCHING_CAMPAIGN("no_matching_campaign"),
}

internal data class PlacementEvaluationResult(
    internal val matched: PublicScreenManifestCampaign?,
    internal val decisionReason: PlacementDecisionReason,
    internal val evaluatedCampaigns: List<EvaluatedCampaign>,
) {
    /**
     * Maps an unmatched online placement evaluation to the exact [FallbackEligibility] reason
     * so Tier 2 offline fallback is never invoked for valid online decisions.
     */
    internal fun fallbackEligibility(): FallbackEligibility {
        if (matched != null) return FallbackEligibility.UNAVAILABLE
        if (decisionReason == PlacementDecisionReason.NO_CAMPAIGNS) {
            return FallbackEligibility.ONLINE_NO_MATCH
        }
        val reasons = evaluatedCampaigns.map { it.reason }
        return when {
            CampaignEvaluationReason.BLOCKED_REVISION in reasons -> FallbackEligibility.REVISION_BLOCKED
            CampaignEvaluationReason.FREQUENCY_CAP_REACHED in reasons -> FallbackEligibility.FREQUENCY_CAP_REACHED
            reasons.any {
                it == CampaignEvaluationReason.BEFORE_START ||
                    it == CampaignEvaluationReason.AFTER_END ||
                    it == CampaignEvaluationReason.COUNTRY_MISMATCH ||
                    it == CampaignEvaluationReason.PLATFORM_MISMATCH ||
                    it == CampaignEvaluationReason.VERSION_BELOW_MIN ||
                    it == CampaignEvaluationReason.VERSION_ABOVE_MAX ||
                    it == CampaignEvaluationReason.MISSING_ENTITLEMENT ||
                    it == CampaignEvaluationReason.ATTRIBUTE_MISMATCH
            } -> FallbackEligibility.TARGETING_REJECTED
            else -> FallbackEligibility.ONLINE_NO_MATCH
        }
    }
}

/**
 * Exposure payload emitted exactly once on first visible frame for screen telemetry.
 */
internal data class ScreenShownExposure(
    internal val placementId: String,
    internal val campaignId: String?,
    internal val variantId: String?,
    internal val splitVersion: Int?,
    internal val presentationId: String,
    internal val screenId: String,
    internal val revisionId: String,
    internal val buildId: String,
    internal val environment: String,
    internal val occurredAt: String,
    internal val appUserId: String?,
)

/**
 * Handle for a prepared presentation holding the single presentation lock until
 * [dismiss] (or pre-commit [cancel]).
 */
internal class PreparedPresentation internal constructor(
    internal val presentationId: String,
    internal val placementKey: String,
    internal val campaignId: String?,
    internal val variantId: String?,
    internal val splitVersion: Int?,
    internal val screenId: String,
    internal val revisionId: String,
    internal val buildId: String,
    internal val environment: String,
    internal val pack: VerifiedScreenPack,
    internal val isOfflineFallback: Boolean,
    private val commitAction: (String?, Double) -> Boolean,
    internal val nowEpochSecondsProvider: () -> Double,
    private val dismissAction: (FlowDismissReason) -> Unit,
    private val cancelAction: () -> Unit,
    private val navigationAction: (String, String) -> Unit = { _, _ -> },
    private val cancelIfUnexposedAction: () -> Boolean = {
        cancelAction()
        true
    },
) {
    /**
     * Atomically commits sticky assignment, frequency impression, and emits `screen_shown`
     * strictly once while the presentation is active and the operation epoch is unchanged.
     */
    internal fun commitFirstVisibleFrame(
        stepId: String? = null,
        visibleAt: Double = nowEpochSecondsProvider(),
    ): Boolean = commitAction(stepId, visibleAt)

    internal fun onStepChanged(actionType: String, stepId: String) = navigationAction(actionType, stepId)

    /** Builds purchase attribution metadata, or `null` in preview mode. */
    @InternalAppActorScreensApi
    internal fun screenContext(
        packageKey: String? = null,
        stepId: String? = null,
    ): AppActorScreensScreenContext? {
        if (environment.equals("preview", ignoreCase = true)) return null
        return AppActorScreensScreenContext(
            placementId = placementKey,
            campaignId = campaignId,
            variantId = variantId,
            splitVersion = splitVersion,
            presentationId = presentationId,
            screenId = screenId,
            revisionId = revisionId,
            buildId = buildId,
            environment = environment.takeIf { it == "production" || it == "sandbox" },
            packageKey = packageKey?.trim()?.takeIf { it.isNotEmpty() },
            stepId = stepId,
        )
    }

    /**
     * Ends the presentation and releases the single presentation lock. If called before
     * [commitFirstVisibleFrame], also releases any frequency reservation with zero exposure.
     */
    internal fun dismiss(reason: FlowDismissReason = FlowDismissReason.HOST_DISMISSED): Unit = dismissAction(reason)

    /**
     * Aborts an uncommitted presentation, releasing its frequency reservation and lock with
     * zero exposure and zero sticky assignment. No-op once committed.
     */
    internal fun cancel(): Unit = cancelAction()

    /**
     * Attempts to cancel while unexposed (`READY` or already `ENDED`). Returns `false` if an
     * impression has already been committed (`COMMITTED`), indicating the caller must call
     * [dismiss] to release the active presentation lock.
     */
    internal fun cancelIfUnexposed(): Boolean = cancelIfUnexposedAction()
}
