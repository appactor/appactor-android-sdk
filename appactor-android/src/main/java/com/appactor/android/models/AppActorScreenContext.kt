package com.appactor.android.models

import kotlinx.serialization.Serializable

/**
 * Bounded, PII-free screen attribution context carried on queued and verified receipts.
 */
@Serializable
internal data class AppActorScreenContext(
    val placementId: String? = null,
    val campaignId: String? = null,
    val variantId: String? = null,
    val splitVersion: Int? = null,
    val presentationId: String? = null,
    val screenId: String? = null,
    val revisionId: String? = null,
    val buildId: String? = null,
    val environment: String? = null,
    val packageKey: String? = null,
    val stepId: String? = null,
)
