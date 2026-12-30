package com.appactor.android.billing

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.internal.logging.AppActorLogger
import com.appactor.android.models.AppActorPricingPhase
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorRecurrenceMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GooglePlayStoreAdapterTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    /**
     * Creates a MockK-based AppActorGoogleBillingClient with configurable behavior.
     *
     * Captures launchPurchase arguments (offerToken, oldPurchaseToken, replacementMode)
     * for assertion via the returned [MockBillingClientCaptures].
     */
    private fun createMockBillingClient(
        productDetails: List<AppActorBillingProductDetailsPayload> = emptyList(),
        activePurchasesByType: Map<AppActorProductType, List<AppActorBillingPurchasePayload>> = emptyMap(),
        purchaseHistoryByType: Map<AppActorProductType, List<AppActorBillingPurchaseHistoryPayload>> = emptyMap(),
        launchResult: AppActorBillingLaunchResult = AppActorBillingLaunchResult.Cancelled,
        purchaseUpdates: Flow<AppActorBillingPurchaseUpdate> = emptyFlow(),
    ): Pair<AppActorGoogleBillingClient, MockBillingClientCaptures> {
        val offerTokenSlot = slot<String?>()
        val oldPurchaseTokenSlot = slot<String?>()
        val replacementModeSlot = slot<Int?>()
        val queryProductsCalls = mutableListOf<List<AppActorBillingQueryProduct>>()

        val mock = mockk<AppActorGoogleBillingClient>(relaxed = true)

        coEvery { mock.queryProductDetails(any()) } coAnswers {
            val requestedProducts = firstArg<List<AppActorBillingQueryProduct>>()
            queryProductsCalls += requestedProducts
            productDetails.filter { payload ->
                requestedProducts.any { requested ->
                    requested.productId == payload.productId &&
                        requested.matches(payload)
                }
            }
        }

        coEvery {
            mock.launchPurchase(
                activity = any(),
                productDetails = any(),
                productType = any(),
                offerToken = captureNullable(offerTokenSlot),
                obfuscatedAccountId = any(),
                oldPurchaseToken = captureNullable(oldPurchaseTokenSlot),
                replacementMode = captureNullable(replacementModeSlot),
            )
        } returns launchResult

        coEvery { mock.queryPurchases(any()) } coAnswers {
            val productType = firstArg<AppActorProductType>()
            activePurchasesByType[productType].orEmpty()
        }

        coEvery { mock.queryPurchaseHistory(any()) } coAnswers {
            val productType = firstArg<AppActorProductType>()
            purchaseHistoryByType[productType].orEmpty()
        }

        every { mock.purchaseUpdates() } returns purchaseUpdates

        val captures = MockBillingClientCaptures(
            offerTokenSlot = offerTokenSlot,
            oldPurchaseTokenSlot = oldPurchaseTokenSlot,
            replacementModeSlot = replacementModeSlot,
            queryProductsCalls = queryProductsCalls,
        )

        return mock to captures
    }

    private data class MockBillingClientCaptures(
        val offerTokenSlot: io.mockk.CapturingSlot<String?>,
        val oldPurchaseTokenSlot: io.mockk.CapturingSlot<String?>,
        val replacementModeSlot: io.mockk.CapturingSlot<Int?>,
        val queryProductsCalls: List<List<AppActorBillingQueryProduct>>,
    ) {
        val lastLaunchOfferToken: String?
            get() = if (offerTokenSlot.isCaptured) offerTokenSlot.captured else null
        val lastLaunchOldPurchaseToken: String?
            get() = if (oldPurchaseTokenSlot.isCaptured) oldPurchaseTokenSlot.captured else null
        val lastLaunchReplacementMode: Int?
            get() = if (replacementModeSlot.isCaptured) replacementModeSlot.captured else null
    }

    /** One base plan (monthly001) with a free-trial offer (trial7d) the user is eligible for. */
    private fun monthlyWithTrialProductDetails() = AppActorBillingProductDetailsPayload(
        productId = "com.appactor.pro.monthly",
        productType = AppActorProductType.Subscription,
        subscriptionOffers = listOf(
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = "monthly001",
                offerId = null,
                offerToken = "base-plan-token",
                pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 9_990_000, currencyCode = "USD")),
            ),
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = "monthly001",
                offerId = "trial7d",
                offerToken = "trial-token",
                pricingPhases = listOf(
                    AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0, currencyCode = "USD"),
                    AppActorPricingPhase(priceAmountMicros = 9_990_000, currencyCode = "USD"),
                ),
            ),
        ),
    )

    @Test
    fun `query product details resolves matching base plan and offer`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    title = "Pro Monthly",
                    displayName = "AppActor Pro Monthly",
                    description = "desc",
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = null,
                            offerToken = "base-plan-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(
                                    formattedPrice = "$9.99",
                                    priceAmountMicros = 9_990_000,
                                    currencyCode = "USD",
                                ),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            offerToken = "intro-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(
                                    formattedPrice = "$4.99",
                                    priceAmountMicros = 4_990_000,
                                    currencyCode = "USD",
                                ),
                            ),
                        ),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                )
            )
        )

        assertEquals(1, products.size)
        assertEquals("$4.99", products.first().localizedPrice)
        assertEquals(4_990_000L, products.first().priceAmountMicros)
        assertEquals("USD", products.first().currencyCode)
        assertEquals("monthly001", products.first().basePlanId)
        assertEquals("intro7d", products.first().offerId)
    }

    @Test
    fun `auto-selected free-trial offer exposes its pricing phases on the resolved product`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.weekly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "weekly001",
                            offerId = null,
                            offerToken = "base-plan-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(
                                    billingPeriod = "P1W",
                                    priceAmountMicros = 39_990_000,
                                    formattedPrice = "₺39.99",
                                    currencyCode = "TRY",
                                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                                ),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "weekly001",
                            offerId = "trial3d",
                            offerToken = "trial-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(
                                    billingPeriod = "P3D",
                                    priceAmountMicros = 0,
                                    formattedPrice = "Free",
                                    currencyCode = "TRY",
                                    billingCycleCount = 1,
                                    recurrenceMode = AppActorRecurrenceMode.FiniteRecurring,
                                ),
                                AppActorPricingPhase(
                                    billingPeriod = "P1W",
                                    priceAmountMicros = 39_990_000,
                                    formattedPrice = "₺39.99",
                                    currencyCode = "TRY",
                                    recurrenceMode = AppActorRecurrenceMode.InfiniteRecurring,
                                ),
                            ),
                        ),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.weekly",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "weekly001",
                    offerId = null,
                )
            )
        )

        val resolved = products.single()
        assertEquals("trial3d", resolved.offerId)
        assertEquals(2, resolved.pricingPhases.size)
        val trialPhase = resolved.pricingPhases.first()
        assertTrue(trialPhase.isFreeTrial)
        assertEquals("P3D", trialPhase.billingPeriod)
        assertEquals(3, trialPhase.period?.numberOfUnits)
        // Existing single-price fields still reflect the recurring price, unchanged.
        assertEquals("₺39.99", resolved.localizedPrice)
        assertEquals(39_990_000L, resolved.priceAmountMicros)
    }

    @Test
    fun `query product details resolves subscriptions even when request type is unknown`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            offerToken = "intro-token",
                            pricingPhases = listOf(AppActorPricingPhase(formattedPrice = "$4.99")),
                        )
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Unknown,
                    basePlanId = "monthly001",
                    offerId = "intro7d",
                )
            )
        )

        assertEquals(1, products.size)
        assertEquals(AppActorProductType.Subscription, products.single().productType)
        assertEquals("intro7d", products.single().offerId)
    }

    @Test
    fun `query product details resolves ambiguous request when only one subscription offer exists`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            offerToken = "intro-token",
                            pricingPhases = listOf(AppActorPricingPhase(formattedPrice = "$4.99")),
                        )
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Unknown,
                )
            )
        )

        assertEquals(1, products.size)
        assertEquals(AppActorProductType.Subscription, products.single().productType)
        assertEquals("intro7d", products.single().offerId)
        assertEquals(2, captures.queryProductsCalls.size)
    }

    @Test
    fun `query product details resolves ambiguous request when only one inapp payload exists`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(
                        formattedPrice = "$1.99",
                        priceAmountMicros = 1_990_000,
                        currencyCode = "USD",
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Unknown,
                )
            )
        )

        assertEquals(1, products.size)
        assertEquals("com.appactor.coins.100", products.single().productId)
        assertEquals("$1.99", products.single().localizedPrice)
        assertEquals(2, captures.queryProductsCalls.size)
    }

    @Test
    fun `query product details maps one time products`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    title = "100 Coins",
                    displayName = "100 Coins",
                    description = "desc",
                    oneTimeOffer = AppActorStorePricing(
                        formattedPrice = "$1.99",
                        priceAmountMicros = 1_990_000,
                        currencyCode = "USD",
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                )
            )
        )

        assertEquals("$1.99", products.first().localizedPrice)
        assertEquals(1_990_000L, products.first().priceAmountMicros)
        assertEquals("USD", products.first().currencyCode)
        assertNull(products.first().offerId)
    }

    @Test
    fun `query product details falls back from subs to inapp for one time products`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(
                        formattedPrice = "$1.99",
                        priceAmountMicros = 1_990_000,
                        currencyCode = "USD",
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                )
            )
        )

        assertEquals(1, products.size)
        assertEquals(AppActorProductType.Consumable, products.single().productType)
        assertEquals(2, captures.queryProductsCalls.size)
        assertEquals(AppActorProductType.Subscription, captures.queryProductsCalls[0].single().productType)
        assertEquals(AppActorProductType.NonConsumable, captures.queryProductsCalls[1].single().productType)
    }

    @Test
    fun `query product details logs unresolved product references`() = kotlinx.coroutines.runBlocking {
        val previousHandler = AppActorLogger.logHandler
        val messages = mutableListOf<String>()
        AppActorLogger.logHandler = { _, message, _, _ -> messages += message }
        try {
            val (billingClient, _) = createMockBillingClient(
                productDetails = listOf(
                    AppActorBillingProductDetailsPayload(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        subscriptionOffers = listOf(
                            AppActorBillingSubscriptionOfferPayload(
                                basePlanId = "monthly001",
                                offerId = "intro7d",
                                offerToken = "intro",
                            )
                        ),
                    )
                )
            )
            val adapter = GooglePlayStoreAdapter(context, billingClient)

            val products = adapter.queryProductDetails(
                listOf(
                    AppActorStoreProductRequest(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        basePlanId = "monthly001",
                        offerId = "missing-offer",
                    )
                )
            )

            assertTrue(products.isEmpty())
            assertTrue(messages.any { it.contains("No matching Play subscription offer") })
            assertTrue(messages.any { it.contains("productId=com.appactor.pro.monthly") && it.contains("offerId=missing-offer") })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun `query product details keeps mixed type ambiguous requests unresolved after querying both catalogs`() = kotlinx.coroutines.runBlocking {
        val previousHandler = AppActorLogger.logHandler
        val messages = mutableListOf<String>()
        AppActorLogger.logHandler = { _, message, _, _ -> messages += message }
        try {
            val (billingClient, captures) = createMockBillingClient(
                productDetails = listOf(
                    AppActorBillingProductDetailsPayload(
                        productId = "com.appactor.mixed",
                        productType = AppActorProductType.Subscription,
                        subscriptionOffers = listOf(
                            AppActorBillingSubscriptionOfferPayload(
                                basePlanId = "monthly001",
                                offerId = "intro7d",
                                offerToken = "intro",
                            )
                        ),
                    ),
                    AppActorBillingProductDetailsPayload(
                        productId = "com.appactor.mixed",
                        productType = AppActorProductType.Consumable,
                        oneTimeOffer = AppActorStorePricing(formattedPrice = "$1.99"),
                    ),
                )
            )
            val adapter = GooglePlayStoreAdapter(context, billingClient)

            val products = adapter.queryProductDetails(
                listOf(
                    AppActorStoreProductRequest(
                        productId = "com.appactor.mixed",
                        productType = AppActorProductType.Unknown,
                    )
                )
            )

            assertTrue(products.isEmpty())
            assertEquals(2, captures.queryProductsCalls.size)
            assertTrue(messages.any { it.contains("matched both SUBS and INAPP") && it.contains("com.appactor.mixed") })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun `launch purchase maps purchased payload back to request`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "intro7d",
                            offerToken = "intro-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(
                                    formattedPrice = "$4.99",
                                    priceAmountMicros = 4_990_000,
                                    currencyCode = "USD",
                                ),
                            ),
                        )
                    ),
                )
            ),
            launchResult = AppActorBillingLaunchResult.Purchased(
                purchases = listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.pro.monthly"),
                        productType = AppActorProductType.Subscription,
                        purchaseToken = "token_123",
                        orderId = "GPA.1234",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                        isAutoRenewing = true,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "intro7d",
        )
        adapter.queryProductDetails(listOf(request))

        val result = adapter.launchPurchase(
            activity = Activity(),
            request = request,
        ) as AppActorStorePurchaseLaunchResult.Purchased

        assertEquals("token_123", result.purchases.first().purchaseToken)
        assertEquals("monthly001", result.purchases.first().basePlanId)
        assertEquals("intro7d", result.purchases.first().offerId)
        assertEquals(4_990_000L, result.purchases.first().priceAmountMicros)
        assertEquals("USD", result.purchases.first().currencyCode)
        assertEquals("intro-token", captures.lastLaunchOfferToken)
    }

    @Test
    fun `launch purchase labels a deferred change with the product play reports`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.basic",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly",
                            offerId = null,
                            offerToken = "basic-token",
                            pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 1_990_000, currencyCode = "USD")),
                        )
                    ),
                )
            ),
            // Until the next renewal the new token still lists the product being replaced.
            launchResult = AppActorBillingLaunchResult.Purchased(
                purchases = listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.premium"),
                        productType = AppActorProductType.Subscription,
                        purchaseToken = "deferred_token",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.basic",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly",
            oldPurchaseToken = "premium_token",
        )
        adapter.queryProductDetails(listOf(request))

        val purchase = (adapter.launchPurchase(Activity(), request) as AppActorStorePurchaseLaunchResult.Purchased)
            .purchases
            .single()

        assertEquals("com.appactor.premium", purchase.productId)
        assertEquals(AppActorProductType.Subscription, purchase.productType)
        assertEquals("deferred_token", purchase.purchaseToken)
        assertNull(purchase.basePlanId)
        assertNull(purchase.priceAmountMicros)
    }

    @Test
    fun `launch purchase rejects unavailable pinned offer instead of silently charging base plan`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(monthlyWithTrialProductDetails()),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val pinnedUnavailable = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "intro7d",
        )
        val unpinned = pinnedUnavailable.copy(offerId = null)
        val products = adapter.queryProductDetails(listOf(pinnedUnavailable, unpinned))
        assertEquals(1, products.size)
        val autoSelected = products.single()
        assertEquals("trial7d", autoSelected.offerId)
        assertEquals(unpinned, autoSelected.sourceRequest)

        val error = runCatching {
            adapter.launchPurchase(Activity(), pinnedUnavailable)
        }.exceptionOrNull()
        assertTrue(error is com.appactor.android.models.AppActorError.InvalidOffer)
        assertNull(captures.lastLaunchOfferToken)
    }

    @Test
    fun `launch purchase on an empty cache launches the named base plan without auto-selection`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(monthlyWithTrialProductDetails()),
        )
        // A package kept across reset() reaches a new adapter whose cache is empty.
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        adapter.launchPurchase(
            Activity(),
            AppActorStoreProductRequest(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                basePlanId = "monthly001",
            ),
        )

        assertEquals("base-plan-token", captures.lastLaunchOfferToken)
    }

    @Test
    fun `launch purchase maps one time price snapshot onto purchase`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(
                        formattedPrice = "$1.99",
                        priceAmountMicros = 1_990_000,
                        currencyCode = "USD",
                    ),
                )
            ),
            launchResult = AppActorBillingLaunchResult.Purchased(
                purchases = listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.coins.100"),
                        productType = AppActorProductType.Consumable,
                        purchaseToken = "token_coins_100",
                        orderId = "GPA.5678",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.coins.100",
            productType = AppActorProductType.Consumable,
        )
        adapter.queryProductDetails(listOf(request))

        val result = adapter.launchPurchase(
            activity = Activity(),
            request = request,
        ) as AppActorStorePurchaseLaunchResult.Purchased

        assertEquals(1_990_000L, result.purchases.first().priceAmountMicros)
        assertEquals("USD", result.purchases.first().currencyCode)
    }

    @Test
    fun `launch purchase forwards replacement params to billing client`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.annual",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "annual001",
                            offerToken = "annual-token",
                        )
                    ),
                )
            ),
            launchResult = AppActorBillingLaunchResult.Cancelled,
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.annual",
            productType = AppActorProductType.Subscription,
            basePlanId = "annual001",
            oldPurchaseToken = "old_monthly_token",
            replacementMode = 5,
        )
        adapter.queryProductDetails(listOf(request))

        adapter.launchPurchase(
            activity = Activity(),
            request = request,
        )

        assertEquals("old_monthly_token", captures.lastLaunchOldPurchaseToken)
        assertEquals(5, captures.lastLaunchReplacementMode)
    }

    @Test
    fun `launch purchase omits replacement params when not set`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerToken = "monthly-token",
                        )
                    ),
                )
            ),
            launchResult = AppActorBillingLaunchResult.Cancelled,
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )
        adapter.queryProductDetails(listOf(request))

        adapter.launchPurchase(
            activity = Activity(),
            request = request,
        )

        assertNull(captures.lastLaunchOldPurchaseToken)
        assertNull(captures.lastLaunchReplacementMode)
    }

    @Test
    fun `query active purchases reuses cached product type and offer metadata`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(formattedPrice = "$1.99"),
                )
            ),
            activePurchasesByType = mapOf(
                AppActorProductType.NonConsumable to listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.coins.100"),
                        productType = AppActorProductType.NonConsumable,
                        purchaseToken = "coins_token",
                        orderId = "GPA.inapp.1",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                )
            )
        )

        val purchases = adapter.queryActivePurchases()

        assertEquals(1, purchases.size)
        assertEquals(AppActorProductType.Consumable, purchases.first().productType)
    }

    @Test
    fun `query active purchases sends a subscription without a cached base plan`() = kotlinx.coroutines.runBlocking {
        val basePlan = { basePlanId: String, price: Long ->
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = basePlanId,
                offerId = null,
                offerToken = "$basePlanId-token",
                pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = price, currencyCode = "USD")),
            )
        }
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(basePlan("monthly", 4_990_000), basePlan("annual", 39_990_000)),
                )
            ),
            activePurchasesByType = mapOf(
                AppActorProductType.Subscription to listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.pro"),
                        productType = AppActorProductType.Subscription,
                        purchaseToken = "annual_token",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = true,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        adapter.queryProductDetails(
            listOf("monthly", "annual").map { basePlanId ->
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro",
                    productType = AppActorProductType.Subscription,
                    basePlanId = basePlanId,
                )
            }
        )

        val purchase = adapter.queryActivePurchases().single()

        assertEquals(AppActorProductType.Subscription, purchase.productType)
        assertNull(purchase.basePlanId)
        assertNull(purchase.offerId)
        assertNull(purchase.priceAmountMicros)
    }

    @Test
    fun `resolve direct purchase request fails when underspecified subscription target is ambiguous`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = null, offerToken = "base"),
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = "intro7d", offerToken = "intro"),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val error = runCatching {
            adapter.resolveDirectPurchaseRequest(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Unknown,
                )
            )
        }.exceptionOrNull()

        assertTrue(error is com.appactor.android.models.AppActorError.InvalidConfiguration)
    }

    @Test
    fun `resolve direct purchase request fails when one time product type cannot be inferred`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.NonConsumable,
                    oneTimeOffer = AppActorStorePricing(formattedPrice = "$1.99"),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val error = runCatching {
            adapter.resolveDirectPurchaseRequest(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Unknown,
                )
            )
        }.exceptionOrNull()

        assertTrue(error is com.appactor.android.models.AppActorError.InvalidConfiguration)
    }

    @Test
    fun `resolve direct purchase request keeps explicit subscription target exact`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = null, offerToken = "base"),
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = "intro7d", offerToken = "intro"),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val request = adapter.resolveDirectPurchaseRequest(
            AppActorStoreProductRequest(
                productId = "com.appactor.pro.monthly",
                productType = AppActorProductType.Subscription,
                basePlanId = "monthly001",
                offerId = "intro7d",
            )
        )

        assertEquals(AppActorProductType.Subscription, request.productType)
        assertEquals("monthly001", request.basePlanId)
        assertEquals("intro7d", request.offerId)
    }

    @Test
    fun `resolve direct purchase request rejects explicit one time type that contradicts cached catalog metadata`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(formattedPrice = "$1.99"),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                )
            )
        )

        val error = runCatching {
            adapter.resolveDirectPurchaseRequest(
                AppActorStoreProductRequest(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.NonConsumable,
                )
            )
        }.exceptionOrNull()

        assertTrue(error is com.appactor.android.models.AppActorError.InvalidConfiguration)
        assertTrue(error?.message?.contains("Conflicting Play one-time target") == true)
    }

    @Test
    fun `query product details omits unavailable requested offer instead of falling back to base plan or another offer`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = null, offerToken = "base"),
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = "intro7d", offerToken = "intro"),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "monthly001",
                    offerId = "wrong-offer",
                )
            )
        )

        assertTrue(products.isEmpty())
    }

    @Test
    fun `returning user whose trial offer is unavailable fails with InvalidOffer instead of silent base plan charge`() = kotlinx.coroutines.runBlocking {
        val previousHandler = AppActorLogger.logHandler
        val messages = mutableListOf<String>()
        AppActorLogger.logHandler = { _, message, _, _ -> messages += message }
        try {
            val (billingClient, captures) = createMockBillingClient(
                productDetails = listOf(
                    AppActorBillingProductDetailsPayload(
                        productId = "com.appactor.weeklytrial",
                        productType = AppActorProductType.Subscription,
                        subscriptionOffers = listOf(
                            AppActorBillingSubscriptionOfferPayload(basePlanId = "weeklytrial", offerId = null, offerToken = "base"),
                        ),
                    )
                )
            )
            val adapter = GooglePlayStoreAdapter(context, billingClient)
            val trialRequest = AppActorStoreProductRequest(
                productId = "com.appactor.weeklytrial",
                productType = AppActorProductType.Subscription,
                basePlanId = "weeklytrial",
                offerId = "trial",
            )

            assertTrue(adapter.queryProductDetails(listOf(trialRequest)).isEmpty())
            val error = runCatching {
                adapter.launchPurchase(Activity(), trialRequest)
            }.exceptionOrNull()
            assertTrue(error is com.appactor.android.models.AppActorError.InvalidOffer)
            assertNull(captures.lastLaunchOfferToken)
            assertTrue(messages.any { it.contains("refusing silent base-plan fallback") && it.contains("offerId=trial") })
        } finally {
            AppActorLogger.logHandler = previousHandler
        }
    }

    @Test
    fun `expired ProductDetails TTL refreshes before launch and fails if promo offer disappeared or phases changed`() = kotlinx.coroutines.runBlocking {
        var elapsedMs = 1_000L
        var availableOffers = listOf(
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = "monthly001",
                offerId = null,
                offerToken = "base-token",
                pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 9_990_000, currencyCode = "USD", billingPeriod = "P1M")),
            ),
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = "monthly001",
                offerId = "trial7d",
                offerToken = "trial-token",
                pricingPhases = listOf(
                    AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0, currencyCode = "USD"),
                    AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000, currencyCode = "USD"),
                ),
            ),
        )
        val queryCount = mutableListOf<Int>()
        val billingClient = mockk<AppActorGoogleBillingClient>(relaxed = true)
        coEvery { billingClient.queryProductDetails(any()) } coAnswers {
            queryCount += 1
            listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = availableOffers,
                )
            )
        }
        val adapter = GooglePlayStoreAdapter(context, billingClient, elapsedRealtimeMs = { elapsedMs })
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
            offerId = "trial7d",
            expectedPricingPhases = listOf(
                AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0, currencyCode = "USD"),
                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000, currencyCode = "USD"),
            ),
        )

        adapter.queryProductDetails(listOf(request))
        assertEquals(1, queryCount.size)

        // Advance past 5-minute TTL and remove the trial offer on Play.
        elapsedMs += 5 * 60 * 1_000L
        availableOffers = listOf(availableOffers.first())

        val expiredError = runCatching {
            adapter.launchPurchase(Activity(), request)
        }.exceptionOrNull()
        assertTrue(expiredError is com.appactor.android.models.AppActorError.InvalidOffer)
        assertEquals(2, queryCount.size)

        // Restore offer with a higher recurring price and verify forceRefresh catches changed phases.
        availableOffers = listOf(
            AppActorBillingSubscriptionOfferPayload(
                basePlanId = "monthly001",
                offerId = "trial7d",
                offerToken = "trial-token-v2",
                pricingPhases = listOf(
                    AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0, currencyCode = "USD"),
                    AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 12_990_000, currencyCode = "USD"),
                ),
            ),
        )
        val changedError = runCatching {
            adapter.launchPurchase(Activity(), request, forceRefresh = true)
        }.exceptionOrNull()
        assertTrue(changedError is com.appactor.android.models.AppActorError.InvalidOffer)
        assertEquals(3, queryCount.size)
    }

    @Test
    fun `query product details fails fast when base plan matches multiple offers`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = "intro7d", offerToken = "intro"),
                        AppActorBillingSubscriptionOfferPayload(basePlanId = "monthly001", offerId = "winback", offerToken = "winback"),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val error = runCatching {
            adapter.queryProductDetails(
                listOf(
                    AppActorStoreProductRequest(
                        productId = "com.appactor.pro.monthly",
                        productType = AppActorProductType.Subscription,
                        basePlanId = "monthly001",
                    )
                )
            )
        }.exceptionOrNull()

        assertTrue(error is com.appactor.android.models.AppActorError.InvalidConfiguration)
    }

    @Test
    fun `only paid purchases are active even in a mixed Play response`() = kotlinx.coroutines.runBlocking {
        val paid = AppActorBillingPurchasePayload(
            products = listOf("coins"), productType = AppActorProductType.NonConsumable,
            purchaseToken = "paid", purchaseTimeMillis = 1000, purchaseState = AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
        )
        val (client, _) = createMockBillingClient(activePurchasesByType = mapOf(
            AppActorProductType.NonConsumable to listOf(
                paid, paid.copy(purchaseToken = "waiting", purchaseState = AppActorStorePurchaseState.Pending),
                paid.copy(purchaseToken = "unknown", purchaseState = AppActorStorePurchaseState.Unknown),
            )
        ))
        val active = GooglePlayStoreAdapter(context, client).queryActivePurchases()
        assertEquals(listOf("paid"), active.map { it.purchaseToken })
    }

    @Test
    fun `query active purchases keeps unresolved one time products as unknown instead of misclassifying them`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            activePurchasesByType = mapOf(
                AppActorProductType.NonConsumable to listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.unknown.inapp"),
                        productType = AppActorProductType.NonConsumable,
                        purchaseToken = "unknown_token",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val purchases = adapter.queryActivePurchases()

        assertEquals(1, purchases.size)
        assertEquals(AppActorProductType.Unknown, purchases.single().productType)
    }

    @Test
    fun `query active purchases keeps cold start inapp payloads unknown even when product details exist`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.coins.100",
                    productType = AppActorProductType.Consumable,
                    oneTimeOffer = AppActorStorePricing(formattedPrice = "$1.99"),
                )
            ),
            activePurchasesByType = mapOf(
                AppActorProductType.NonConsumable to listOf(
                    AppActorBillingPurchasePayload(
                        products = listOf("com.appactor.coins.100"),
                        productType = AppActorProductType.NonConsumable,
                        purchaseToken = "coins_token",
                        purchaseTimeMillis = 1_710_000_000_000,
                        purchaseState = AppActorStorePurchaseState.Purchased,
                        isAcknowledged = false,
                    )
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val purchases = adapter.queryActivePurchases()

        assertEquals(1, purchases.size)
        assertEquals(AppActorProductType.Unknown, purchases.single().productType)
    }

    @Test
    fun `query purchase history maps subscription records and keeps unresolved inapp records unknown`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            purchaseHistoryByType = mapOf(
                AppActorProductType.Subscription to listOf(
                    AppActorBillingPurchaseHistoryPayload(
                        products = listOf("com.appactor.pro.monthly"),
                        productType = AppActorProductType.Subscription,
                        purchaseToken = "history_sub_123",
                        purchaseTimeMillis = 1_710_000_000_000,
                        rawPurchaseData = "{\"purchaseToken\":\"history_sub_123\"}",
                        purchaseSignature = "signature_sub_123",
                    )
                ),
                AppActorProductType.NonConsumable to listOf(
                    AppActorBillingPurchaseHistoryPayload(
                        products = listOf("com.appactor.unknown.inapp"),
                        productType = AppActorProductType.Unknown,
                        purchaseToken = "history_inapp_123",
                        purchaseTimeMillis = 1_710_000_100_000,
                    )
                ),
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val history = adapter.queryPurchaseHistory()

        assertEquals(2, history.size)
        assertEquals(AppActorProductType.Subscription, history.first { it.purchaseToken == "history_sub_123" }.productType)
        assertEquals(AppActorProductType.Unknown, history.first { it.purchaseToken == "history_inapp_123" }.productType)
    }

    @Test
    fun `purchase updates resolve out of band purchases through active purchase scan`() = kotlinx.coroutines.runBlocking {
        val activePurchase = AppActorBillingPurchasePayload(
            products = listOf("com.appactor.pro.monthly"),
            productType = AppActorProductType.Subscription,
            purchaseToken = "token_update_123",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
            isAutoRenewing = true,
        )
        val (billingClient, _) = createMockBillingClient(
            activePurchasesByType = mapOf(
                AppActorProductType.Subscription to listOf(activePurchase),
            ),
            purchaseUpdates = flowOf(
                AppActorBillingPurchaseUpdate(
                    purchaseTokens = setOf("token_update_123"),
                    purchases = listOf(
                        activePurchase.copy(productType = AppActorProductType.Unknown)
                    ),
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val purchases = adapter.purchaseUpdates().first()

        assertEquals(1, purchases.size)
        assertEquals(AppActorProductType.Subscription, purchases.single().productType)
        assertEquals("token_update_123", purchases.single().purchaseToken)
    }

    @Test
    fun `purchase updates keep unresolved inapp payloads as unknown instead of dropping them`() = kotlinx.coroutines.runBlocking {
        val update = AppActorBillingPurchasePayload(
            products = listOf("com.appactor.unknown.inapp"),
            productType = AppActorProductType.Unknown,
            purchaseToken = "token_unknown_inapp",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = AppActorStorePurchaseState.Purchased,
            isAcknowledged = false,
        )
        val (billingClient, _) = createMockBillingClient(
            purchaseUpdates = flowOf(
                AppActorBillingPurchaseUpdate(
                    purchaseTokens = setOf("token_unknown_inapp"),
                    purchases = listOf(update),
                )
            ),
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val purchases = adapter.purchaseUpdates().first()

        assertEquals(1, purchases.size)
        assertEquals(AppActorProductType.Unknown, purchases.single().productType)
        assertEquals("token_unknown_inapp", purchases.single().purchaseToken)
    }

    @Test
    fun `query product details auto-selects the free trial offer when no offer id is requested`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = null,
                            offerToken = "base-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "trial7d",
                            offerToken = "trial-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0),
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )

        val products = adapter.queryProductDetails(listOf(request))

        // No explicit offerId -> the eligible free trial is auto-applied,
        // instead of deterministically charging the base-plan full price.
        assertEquals(1, products.size)
        assertEquals("monthly001", products.single().basePlanId)
        assertEquals("trial7d", products.single().offerId)

        // The package shows the auto-selected offer, so its purchase names it.
        adapter.launchPurchase(activity = Activity(), request = request.copy(offerId = products.single().offerId))

        assertEquals("trial-token", captures.lastLaunchOfferToken)
    }

    @Test
    fun `explicit offer id bypasses auto-selection entirely`() = kotlinx.coroutines.runBlocking {
        val (billingClient, _) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = null,
                            offerToken = "base-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "trial30d",
                            offerToken = "trial-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 0),
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "intro499",
                            offerToken = "intro-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 4_990_000),
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)

        val products = adapter.queryProductDetails(
            listOf(
                AppActorStoreProductRequest(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    basePlanId = "monthly001",
                    offerId = "intro499",
                )
            )
        )

        // The pinned offer wins even though another offer (trial30d) would rank higher.
        assertEquals(1, products.size)
        assertEquals("intro499", products.single().offerId)
    }

    @Test
    fun `auto-selection skips offers tagged aa-ignore-offer and falls back to the base plan`() = kotlinx.coroutines.runBlocking {
        val (billingClient, captures) = createMockBillingClient(
            productDetails = listOf(
                AppActorBillingProductDetailsPayload(
                    productId = "com.appactor.pro.monthly",
                    productType = AppActorProductType.Subscription,
                    subscriptionOffers = listOf(
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = null,
                            offerToken = "base-token",
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                        AppActorBillingSubscriptionOfferPayload(
                            basePlanId = "monthly001",
                            offerId = "trial7d",
                            offerToken = "trial-token",
                            offerTags = listOf("aa-ignore-offer"),
                            pricingPhases = listOf(
                                AppActorPricingPhase(billingPeriod = "P1W", priceAmountMicros = 0),
                                AppActorPricingPhase(billingPeriod = "P1M", priceAmountMicros = 9_990_000),
                            ),
                        ),
                    ),
                )
            )
        )
        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val request = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )

        val products = adapter.queryProductDetails(listOf(request))

        assertEquals(1, products.size)
        assertNull(products.single().offerId)

        adapter.launchPurchase(activity = Activity(), request = request)

        assertEquals("base-token", captures.lastLaunchOfferToken)
    }

    @Test
    fun `refreshing product details evicts removed promo offer so stale token cannot launch`() = kotlinx.coroutines.runBlocking {
        var playReturnsTrial = true
        val offerTokenSlot = slot<String?>()
        val billingClient = mockk<AppActorGoogleBillingClient>(relaxed = true)
        val baseOnly = AppActorBillingProductDetailsPayload(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            subscriptionOffers = listOf(
                AppActorBillingSubscriptionOfferPayload(
                    basePlanId = "monthly001",
                    offerId = null,
                    offerToken = "base-plan-token",
                    pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 9_990_000, currencyCode = "USD")),
                ),
            ),
        )
        coEvery { billingClient.queryProductDetails(any()) } coAnswers {
            val requestedProducts = firstArg<List<AppActorBillingQueryProduct>>()
            val payload = if (playReturnsTrial) monthlyWithTrialProductDetails() else baseOnly
            listOf(payload).filter { item ->
                requestedProducts.any { req -> req.productId == item.productId && req.matches(item) }
            }
        }
        coEvery {
            billingClient.launchPurchase(any(), any(), any(), captureNullable(offerTokenSlot), any(), any(), any())
        } returns AppActorBillingLaunchResult.Cancelled

        var elapsedMs = 10_000L
        val adapter = GooglePlayStoreAdapter(context, billingClient, elapsedRealtimeMs = { elapsedMs })
        val unpinned = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )

        // Initial resolution auto-selects trial7d and caches its offer token.
        val initial = adapter.queryProductDetails(listOf(unpinned)).single()
        assertEquals("trial7d", initial.offerId)

        // Play stops returning trial7d; forceRefresh returns only base plan and must evict trial7d.
        playReturnsTrial = false
        elapsedMs += 30_000L
        val refreshed = adapter.queryProductDetails(listOf(unpinned), forceRefresh = true).single()
        assertNull(refreshed.offerId)

        // Attempting to buy the previously returned trial7d package must fail closed without launching.
        val staleTrialRequest = unpinned.copy(offerId = "trial7d")
        val error = runCatching {
            adapter.launchPurchase(Activity(), staleTrialRequest)
        }.exceptionOrNull()
        assertTrue(error is com.appactor.android.models.AppActorError.InvalidOffer)
        assertNull(if (offerTokenSlot.isCaptured) offerTokenSlot.captured else null)

        // Valid base-plan purchase still succeeds cleanly.
        adapter.launchPurchase(Activity(), unpinned)
        assertEquals("base-plan-token", offerTokenSlot.captured)
    }

    @Test
    fun `non-forced product details refresh also evicts superseded promo offer`() = kotlinx.coroutines.runBlocking {
        var playReturnsTrial = true
        val offerTokenSlot = slot<String?>()
        val billingClient = mockk<AppActorGoogleBillingClient>(relaxed = true)
        val baseOnly = AppActorBillingProductDetailsPayload(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            subscriptionOffers = listOf(
                AppActorBillingSubscriptionOfferPayload(
                    basePlanId = "monthly001",
                    offerId = null,
                    offerToken = "base-plan-token",
                    pricingPhases = listOf(AppActorPricingPhase(priceAmountMicros = 9_990_000, currencyCode = "USD")),
                ),
            ),
        )
        coEvery { billingClient.queryProductDetails(any()) } coAnswers {
            val requestedProducts = firstArg<List<AppActorBillingQueryProduct>>()
            val payload = if (playReturnsTrial) monthlyWithTrialProductDetails() else baseOnly
            listOf(payload).filter { item ->
                requestedProducts.any { req -> req.productId == item.productId && req.matches(item) }
            }
        }
        coEvery {
            billingClient.launchPurchase(any(), any(), any(), captureNullable(offerTokenSlot), any(), any(), any())
        } returns AppActorBillingLaunchResult.Cancelled

        val adapter = GooglePlayStoreAdapter(context, billingClient)
        val unpinned = AppActorStoreProductRequest(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            basePlanId = "monthly001",
        )

        assertEquals("trial7d", adapter.queryProductDetails(listOf(unpinned)).single().offerId)

        playReturnsTrial = false
        assertNull(adapter.queryProductDetails(listOf(unpinned), forceRefresh = false).single().offerId)

        val error = runCatching {
            adapter.launchPurchase(Activity(), unpinned.copy(offerId = "trial7d"))
        }.exceptionOrNull()
        assertTrue(error is com.appactor.android.models.AppActorError.InvalidOffer)
        assertNull(if (offerTokenSlot.isCaptured) offerTokenSlot.captured else null)
    }
}

private fun AppActorBillingQueryProduct.matches(
    payload: AppActorBillingProductDetailsPayload,
): Boolean {
    return when (productType) {
        AppActorProductType.Subscription -> payload.productType == AppActorProductType.Subscription
        else -> payload.productType != AppActorProductType.Subscription
    }
}
