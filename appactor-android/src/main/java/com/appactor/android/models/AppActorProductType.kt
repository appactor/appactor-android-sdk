package com.appactor.android.models

public enum class AppActorProductType(public val wireValue: String) {
    Subscription("subscription"),
    NonConsumable("non_consumable"),
    Consumable("consumable"),
    NonRenewingSubscription("non_renewing_subscription"),
    Unknown("unknown");

    public companion object {
        public fun fromWireValue(value: String?): AppActorProductType {
            return entries.firstOrNull { it.wireValue == value } ?: Unknown
        }
    }
}

internal val AppActorProductType.isOneTime: Boolean
    get() = this == AppActorProductType.Consumable || this == AppActorProductType.NonConsumable ||
        this == AppActorProductType.NonRenewingSubscription
