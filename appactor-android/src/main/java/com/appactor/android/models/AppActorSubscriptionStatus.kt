package com.appactor.android.models

public enum class AppActorSubscriptionStatus(public val wireValue: String) {
    Active("active"),
    GracePeriod("grace_period"),
    BillingRetry("billing_retry"),
    Paused("paused"),
    OnHold("on_hold"),
    Expired("expired"),
    Revoked("revoked"),
    Upgraded("upgraded"),
    Unknown("unknown");

    public val isEntitled: Boolean
        get() = this == Active || this == GracePeriod

    public companion object {
        public fun fromWireValue(value: String?): AppActorSubscriptionStatus {
            // The backend sends "grace"; normalize both spellings and "on-hold"/"on_hold".
            if (value == "grace") return GracePeriod
            if (value == "on-hold") return OnHold
            return entries.firstOrNull { it.wireValue == value } ?: Unknown
        }
    }
}
