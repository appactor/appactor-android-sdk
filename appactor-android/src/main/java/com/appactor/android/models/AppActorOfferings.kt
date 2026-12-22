package com.appactor.android.models

public data class AppActorOfferings(
    val current: AppActorOffering? = null,
    val all: Map<String, AppActorOffering> = emptyMap(),
    val productEntitlements: Map<String, List<String>> = emptyMap(),
    val verification: AppActorVerificationResult = AppActorVerificationResult.NotRequested,
) {
    /** Every offering as a list: the current one first, then by [AppActorOffering.offeringKey]. */
    public val allOfferings: List<AppActorOffering>
        get() = all.values.sortedWith(compareBy({ !it.isCurrent }, { it.offeringKey }))

    /**
     * Returns the offering with the given [AppActorOffering.offeringKey] (or fallback server `id`), or `null`.
     *
     * ```kotlin
     * val onboarding = offerings.offering("onboarding")
     * ```
     */
    public fun offering(offeringKey: String): AppActorOffering? =
        all[offeringKey] ?: all.values.firstOrNull { it.offeringKey == offeringKey || it.id == offeringKey }

    /** `offerings["onboarding"]` — same as [offering]. */
    public operator fun get(offeringKey: String): AppActorOffering? = offering(offeringKey)
}
