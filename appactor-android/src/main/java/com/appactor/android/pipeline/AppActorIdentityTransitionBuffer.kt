package com.appactor.android.pipeline

import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.storage.AppActorIdentityStore
import com.appactor.android.storage.isCurrentUsersPurchase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Buffers purchase updates during an in-flight identity switch under a dedicated mutex. */
internal class AppActorIdentityTransitionBuffer(
    private val identityStore: AppActorIdentityStore,
) {

    private val transitionMutex = Mutex()
    private var identityTransitionAppUserId: String? = null
    private val identityTransitionBuffer = mutableListOf<BufferedPurchase>()
    private val maxTransitionBufferSize = MAX_TRANSITION_BUFFER_SIZE

    internal data class BufferedPurchase(
        val purchase: AppActorStorePurchase,
        val capturedAppUserId: String,
        val purchaseUpdateContext: AppActorPaymentProcessor.PurchaseUpdateContext,
    )

    suspend fun begin() {
        transitionMutex.withLock {
            identityTransitionAppUserId = identityStore.currentAppUserId
                ?: identityStore.ensureAppUserId()
        }
    }

    /** Drains buffered purchases and processes each captured-identity group outside the lock. */
    suspend fun end(
        process: suspend (
            appUserId: String,
            purchases: List<AppActorStorePurchase>,
            purchaseUpdateContextOverrides: Map<String, AppActorPaymentProcessor.PurchaseUpdateContext>,
            emitDeferredPurchaseCallback: Boolean,
        ) -> AppActorPurchaseUpdateProcessingResult?,
    ): List<AppActorPurchaseUpdateProcessingResult> {
        val buffered = transitionMutex.withLock {
            val items = identityTransitionBuffer.toList()
            identityTransitionBuffer.clear()
            identityTransitionAppUserId = null
            items
        }
        return buffered.groupBy { it.capturedAppUserId }
            .mapNotNull { (userId, items) ->
                process(
                    userId,
                    items.map { it.purchase },
                    items.associate { it.purchase.purchaseToken to it.purchaseUpdateContext },
                    identityStore.isCurrentUsersPurchase(userId),
                )
            }
    }

    /** Buffers purchases during an active transition, returning any overflow to process immediately. */
    suspend fun bufferIfTransitioning(
        purchases: List<AppActorStorePurchase>,
        purchaseUpdateContextOverrides: Map<String, AppActorPaymentProcessor.PurchaseUpdateContext>,
        resolveContext: (AppActorStorePurchase) -> AppActorPaymentProcessor.PurchaseUpdateContext,
    ): List<BufferedPurchase>? {
        return transitionMutex.withLock {
            val userId = identityTransitionAppUserId ?: return@withLock null
            val overflowPurchases = mutableListOf<BufferedPurchase>()
            purchases.forEach { purchase ->
                val updateContext = purchaseUpdateContextOverrides[purchase.purchaseToken]
                    ?: resolveContext(purchase)
                if (identityTransitionBuffer.size < maxTransitionBufferSize) {
                    identityTransitionBuffer.add(BufferedPurchase(purchase, userId, updateContext))
                } else {
                    overflowPurchases.add(BufferedPurchase(purchase, userId, updateContext))
                    AppActorLogger.warn("[PaymentProcessor] Transition buffer full ($maxTransitionBufferSize), purchase ${purchase.productId} will be processed immediately with captured identity")
                }
            }
            overflowPurchases
        }
    }

    private companion object {
        const val MAX_TRANSITION_BUFFER_SIZE = 50
    }
}
