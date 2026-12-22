package com.appactor.android.models

import java.time.Instant

public data class AppActorPurchaseInfo(
    val store: AppActorStore,
    val productId: String,
    val transactionId: String? = null,
    val originalTransactionId: String? = null,
    val purchaseDate: Instant? = null,
    val isSandbox: Boolean = false,
    val quantity: Int = 1,
)
