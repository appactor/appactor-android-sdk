package com.appactor.android.models

public val AppActorEntitlementInfo.id: String
    get() = identifier

public val AppActorEntitlementInfo.productId: String?
    get() = productIdentifier

public val AppActorEntitlementInfo.storeOrNull: AppActorStore?
    get() = store.takeUnless { it == AppActorStore.Unknown }
