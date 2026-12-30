package com.appactor.android.pipeline

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appactor.android.billing.AppActorStorePurchase
import com.appactor.android.billing.AppActorStorePurchaseState
import com.appactor.android.models.AppActorCancellationReason
import com.appactor.android.models.AppActorConfiguration
import com.appactor.android.models.AppActorCustomerInfo
import com.appactor.android.models.AppActorEntitlementInfo
import com.appactor.android.models.AppActorPeriodType
import com.appactor.android.models.AppActorProductType
import com.appactor.android.models.AppActorStore
import com.appactor.android.models.AppActorSubscriptionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import java.time.Instant
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppActorOfflineCustomerInfoBuilderTests {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val purchase = AppActorStorePurchase(
        productId = "com.appactor.no_ads",
        productType = AppActorProductType.NonConsumable,
        purchaseToken = "token_no_ads",
        purchaseTimeMillis = 1_710_000_000_000,
        purchaseState = AppActorStorePurchaseState.Purchased,
    )

    private fun buildOfflineInfo(baseCustomer: AppActorCustomerInfo? = null): AppActorCustomerInfo =
        AppActorOfflineCustomerInfoBuilder(AppActorConfiguration(context = context, apiKey = "pk_test_123"))
            .buildOfflineCustomerInfo(
                purchase = purchase,
                appUserId = "user_1",
                productEntitlements = mapOf("android:com.appactor.no_ads" to listOf("no_ads")),
                baseCustomer = baseCustomer,
            )!!

    @Test
    fun `a queued purchase keeps the user's other entitlements`() {
        val cached = AppActorCustomerInfo(
            entitlements = mapOf("premium" to AppActorEntitlementInfo(identifier = "premium", isActive = true)),
            appUserId = "user_1",
            managementUrl = "https://play.google.com/store/account/subscriptions",
        )

        val info = buildOfflineInfo(baseCustomer = cached)

        assertEquals(setOf("premium", "no_ads"), info.activeEntitlementKeys)
        assertEquals(cached.managementUrl, info.managementUrl)
        assertTrue(info.isComputedOffline)
    }

    @Test
    fun `an offline entitlement dates its first and latest purchase to the purchase`() {
        val entitlement = buildOfflineInfo().entitlements.getValue("no_ads")

        assertEquals(purchase.purchaseInstant(), entitlement.originalPurchaseDate)
        assertEquals(purchase.purchaseInstant(), entitlement.latestPurchaseDate)
    }

    @Test
    fun `willRenew subscriptionStatus periodType and expirationDate stay accurate without fabrication`() {
        val builder = AppActorOfflineCustomerInfoBuilder(AppActorConfiguration(context = context, apiKey = "pk_test_123"))
        fun sub(isAutoRenewing: Boolean?) = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_sub",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAutoRenewing = isAutoRenewing,
        )

        val cancelled = builder.buildEntitlementInfo("premium", sub(isAutoRenewing = false))
        assertTrue(cancelled.isActive)
        assertFalse(cancelled.willRenew)
        assertEquals(AppActorSubscriptionStatus.Active, cancelled.subscriptionStatus)
        assertEquals(AppActorPeriodType.Unknown, cancelled.periodType)
        assertNull(cancelled.expirationDate)

        val renewing = builder.buildEntitlementInfo("premium", sub(isAutoRenewing = true))
        assertTrue(renewing.isActive)
        assertTrue(renewing.willRenew)

        val unknownRenew = builder.buildEntitlementInfo("premium", sub(isAutoRenewing = null))
        assertTrue(unknownRenew.isActive)
        assertFalse(unknownRenew.willRenew)

        val nonConsumable = builder.buildEntitlementInfo("no_ads", purchase)
        assertFalse(nonConsumable.willRenew)
        assertNull(nonConsumable.subscriptionStatus)
        assertEquals(AppActorPeriodType.Unknown, nonConsumable.periodType)
        assertNull(nonConsumable.expirationDate)
    }

    @Test
    fun `matching active Play entitlement preserves periodType and expirationDate while updating willRenew`() {
        val builder = AppActorOfflineCustomerInfoBuilder(AppActorConfiguration(context = context, apiKey = "pk_test_123"))
        val expiresAt = Instant.parse("2030-06-01T00:00:00Z")
        val existingPlay = AppActorEntitlementInfo(
            identifier = "premium",
            isActive = true,
            productIdentifier = "com.appactor.pro.monthly",
            periodType = AppActorPeriodType.Trial,
            willRenew = true,
            subscriptionStatus = AppActorSubscriptionStatus.Active,
            store = AppActorStore.PlayStore,
            basePlanId = "monthly001",
            expirationDate = expiresAt,
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_sub",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            isAutoRenewing = false,
        )

        val info = builder.buildOfflineCustomerInfo(
            purchase = purchase,
            appUserId = "user_1",
            productEntitlements = mapOf("android:com.appactor.pro.monthly:monthly001" to listOf("premium")),
            baseCustomer = AppActorCustomerInfo(entitlements = mapOf("premium" to existingPlay), appUserId = "user_1"),
        )!!
        val entitlement = info.entitlements.getValue("premium")

        assertEquals(AppActorPeriodType.Trial, entitlement.periodType)
        assertEquals(expiresAt, entitlement.expirationDate)
        assertFalse(entitlement.willRenew)
        assertEquals(AppActorSubscriptionStatus.Active, entitlement.subscriptionStatus)

        // Unknown-period NonConsumable must never be treated as Lifetime overwriting an active server grant.
        val activeStripe = AppActorEntitlementInfo(
            identifier = "no_ads",
            isActive = true,
            productIdentifier = "stripe_no_ads",
            periodType = AppActorPeriodType.Normal,
            store = AppActorStore.Stripe,
            expirationDate = expiresAt,
        )
        val merged = builder.buildOfflineCustomerInfo(
            purchase = this.purchase,
            appUserId = "user_1",
            productEntitlements = mapOf("android:com.appactor.no_ads" to listOf("no_ads")),
            baseCustomer = AppActorCustomerInfo(entitlements = mapOf("no_ads" to activeStripe), appUserId = "user_1"),
        )!!
        assertEquals(AppActorStore.Stripe, merged.entitlements.getValue("no_ads").store)
        assertEquals(expiresAt, merged.entitlements.getValue("no_ads").expirationDate)
    }

    @Test
    fun `matching active GracePeriod Play entitlement preserves grace status and enriches missing ids`() {
        val builder = AppActorOfflineCustomerInfoBuilder(AppActorConfiguration(context = context, apiKey = "pk_test_123"))
        val existingGrace = AppActorEntitlementInfo(
            identifier = "premium",
            isActive = true,
            status = "grace_period",
            productIdentifier = "com.appactor.pro.monthly",
            periodType = AppActorPeriodType.Normal,
            willRenew = false,
            subscriptionStatus = AppActorSubscriptionStatus.GracePeriod,
            store = AppActorStore.PlayStore,
            basePlanId = null,
            offerId = null,
            expirationDate = Instant.parse("2030-06-01T00:00:00Z"),
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_grace",
            purchaseTimeMillis = 1_710_000_000_000,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "intro7d",
            isAutoRenewing = false,
        )

        val info = builder.buildOfflineCustomerInfo(
            purchase = purchase,
            appUserId = "user_1",
            productEntitlements = mapOf("android:com.appactor.pro.monthly:monthly001" to listOf("premium")),
            baseCustomer = AppActorCustomerInfo(entitlements = mapOf("premium" to existingGrace), appUserId = "user_1"),
        )!!
        val entitlement = info.entitlements.getValue("premium")

        assertTrue(entitlement.isActive)
        assertFalse(entitlement.willRenew)
        assertEquals(AppActorSubscriptionStatus.GracePeriod, entitlement.subscriptionStatus)
        assertEquals("grace_period", entitlement.status)
        assertEquals("monthly001", entitlement.basePlanId)
        assertEquals("intro7d", entitlement.offerId)
    }

    @Test
    fun `matching active Play entitlement preserves server metadata and keeps populated offerId`() {
        val builder = AppActorOfflineCustomerInfoBuilder(AppActorConfiguration(context = context, apiKey = "pk_test_123"))
        val serverPurchaseDate = Instant.parse("2025-01-01T00:00:00Z")
        val serverStartsAt = Instant.parse("2025-01-02T00:00:00Z")
        val serverRenewedAt = Instant.parse("2025-02-01T00:00:00Z")
        val billingIssueAt = Instant.parse("2025-02-10T00:00:00Z")
        val existingPlay = AppActorEntitlementInfo(
            identifier = "premium",
            isActive = true,
            status = "active",
            productIdentifier = "com.appactor.pro.monthly",
            periodType = AppActorPeriodType.Normal,
            willRenew = true,
            subscriptionStatus = AppActorSubscriptionStatus.Active,
            store = AppActorStore.PlayStore,
            basePlanId = null,
            offerId = "server_offer",
            cancellationReason = AppActorCancellationReason.CustomerCancelled,
            purchaseDate = serverPurchaseDate,
            startsAt = serverStartsAt,
            renewedAt = serverRenewedAt,
            billingIssueDetectedAt = billingIssueAt,
            activePromotionalOfferType = "intro",
            activePromotionalOfferId = "promo_123",
        )
        val purchase = AppActorStorePurchase(
            productId = "com.appactor.pro.monthly",
            productType = AppActorProductType.Subscription,
            purchaseToken = "tok_meta",
            purchaseTimeMillis = 1_740_000_000_000L,
            purchaseState = AppActorStorePurchaseState.Purchased,
            basePlanId = "monthly001",
            offerId = "play_offer",
            isAutoRenewing = true,
        )

        val entitlement = builder.buildEntitlementInfo(
            key = "premium",
            purchase = purchase,
            existingEntitlement = existingPlay,
        )

        assertEquals(serverRenewedAt, entitlement.renewedAt)
        assertEquals(billingIssueAt, entitlement.billingIssueDetectedAt)
        assertEquals(AppActorCancellationReason.CustomerCancelled, entitlement.cancellationReason)
        assertEquals("intro", entitlement.activePromotionalOfferType)
        assertEquals("promo_123", entitlement.activePromotionalOfferId)
        assertEquals(serverStartsAt, entitlement.startsAt)
        assertEquals(serverPurchaseDate, entitlement.purchaseDate)
        assertEquals("monthly001", entitlement.basePlanId)
        assertEquals("server_offer", entitlement.offerId)
    }
}
