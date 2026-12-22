package com.appactor.android.models

import java.time.Instant

public data class AppActorCustomerInfo(
    val entitlements: Map<String, AppActorEntitlementInfo> = emptyMap(),
    val subscriptions: Map<String, AppActorSubscriptionInfo> = emptyMap(),
    val nonSubscriptions: Map<String, List<AppActorNonSubscription>> = emptyMap(),
    val consumableBalances: Map<String, Int>? = null,
    val tokenBalance: AppActorTokenBalance? = null,
    val snapshotDate: Instant? = null,
    val appUserId: String? = null,
    val requestId: String? = null,
    val requestDate: Instant? = null,
    val firstSeen: Instant? = null,
    val lastSeen: Instant? = null,
    val managementUrl: String? = null,
    val isComputedOffline: Boolean = false,
    val productEntitlements: Map<String, List<String>> = emptyMap(),
    val verification: AppActorVerificationResult = AppActorVerificationResult.NotRequested,
    val duplicateSubscriptionStores: List<String>? = null,
) {
    public val activeEntitlements: Map<String, AppActorEntitlementInfo>
        get() = entitlements.filterValues { it.isActive }

    public val activeSubscriptions: Map<String, AppActorSubscriptionInfo>
        get() = subscriptions.filterValues { it.isActive }

    public val activeEntitlementKeys: Set<String>
        get() = activeEntitlements.keys

    public fun hasActiveEntitlement(key: String): Boolean = entitlements[key]?.isActive == true

    public companion object {
        public val empty: AppActorCustomerInfo = AppActorCustomerInfo()
    }
}

internal fun AppActorCustomerInfo.isSnapshotOlderThan(current: AppActorCustomerInfo): Boolean {
    if (appUserId != current.appUserId || (current.isComputedOffline && !isComputedOffline)) return false
    val currentDate = current.snapshotDate ?: current.requestDate ?: return false
    val incomingDate = snapshotDate ?: requestDate ?: return true
    return incomingDate.isBefore(currentDate)
}
